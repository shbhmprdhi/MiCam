package com.example.feature.surveillance

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import com.example.core.ai.GeminiApiException
import com.example.core.ai.GeminiFreeClient
import com.example.core.data.datastore.MiCamPreferences
import com.example.core.data.datastore.SecureCredentialsStore
import com.example.core.data.db.SurveillanceEventEntity
import com.example.core.data.db.SurveillanceSummaryEntity
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.ConnectionState
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.StreamQuality
import com.example.core.protocol.TraceTag
import com.example.core.protocol.formatTitleCaseCameraName
import com.example.core.stream.StreamEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * Dual-camera surveillance pipeline coordinator:
 *
 * - **Background Watch (360p-only):** Alternates `Ground Floor` / `Main Floor` at ~1 Hz total
 *   to keep Snapdragon 778G cool.
 * - **Foreground Live AI (360p OR 2K):** When `Live AI` is enabled inside `CameraControl`,
 *   captures downscaled `320x180` bitmaps into a `CONFLATED` channel (tracking `droppedFrames`)
 *   and runs ~3–5 fps (`250 ms` cadence) with the single shared `IMAGE`-mode detector behind Mutex.
 * - Emits live box coordinates via dedicated [liveOverlays] (`StateFlow`) read ONLY inside the
 *   Canvas overlay & Detect inspector leaf composables — zero recomposition churn elsewhere.
 * - Maintains a 40-entry [verboseLogs] decision ring buffer for transparent pipeline diagnostics.
 */
class SurveillanceEngine(
    private val context: Context,
    private val streamEngine: StreamEngine,
    private val repository: SurveillanceRepository,
    val detector: EfficientDetObjectDetector,
    val geminiClient: GeminiFreeClient,
    val quotaGuard: GeminiQuotaGuard,
    private val credentialsStore: SecureCredentialsStore,
    private val telegramForwarder: SurveillanceTelegramForwarder
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val motionDetector = MotionDetector()
    private val crossCamLinker = CrossCamLinker()

    private val _status = MutableStateFlow(SurveillanceEngineStatus())
    val status: StateFlow<SurveillanceEngineStatus> = _status.asStateFlow()

    /** Dedicated high-frequency overlay stream read strictly by Canvas overlay & Detect table. */
    private val _liveOverlays = MutableStateFlow<Map<String, LiveOverlayState>>(emptyMap())
    val liveOverlays: StateFlow<Map<String, LiveOverlayState>> = _liveOverlays.asStateFlow()

    /** Rolling last 40 pipeline decision entries for Verbose Inspector. */
    private val _verboseLogs = MutableStateFlow<List<VerboseDecisionEntry>>(emptyList())
    val verboseLogs: StateFlow<List<VerboseDecisionEntry>> = _verboseLogs.asStateFlow()

    val modelStatus: StateFlow<SurveillanceModelStatus> = detector.modelStatus

    private val cooldownByKey = ConcurrentHashMap<String, Long>()
    private val activePersonTrackByCam = ConcurrentHashMap<String, ActivePersonTrack>()
    private val crossCamAlertUntilMs = ConcurrentHashMap<String, Long>()
    private var lastAutoTagMs = 0L
    private var loopJob: Job? = null
    private var fgProducerJob: Job? = null
    private var fgConsumerJob: Job? = null
    private var fgCameraId: String? = null
    private var inferenceTimeSamples = ArrayDeque<Long>()
    private val verboseIdGen = AtomicLong(1L)
    private val droppedFrames = AtomicLong(0L)
    private val hasPendingFrame = AtomicBoolean(false)
    private val frameTimestampsByCam = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private val fgFrameCounter = ConcurrentHashMap<String, Int>()
    private var lastMaskedLogMs = 0L

    private data class CapturedFrame(
        val cameraId: String,
        val bitmap: Bitmap,
        val capturedAtMs: Long
    )

    private var fgChannel: Channel<CapturedFrame>? = null

    private data class ActivePersonTrack(
        val eventId: String,
        val startedMs: Long,
        var lastSeenMs: Long,
        var alertedLoiter: Boolean
    )

    fun startMonitoring() {
        if (loopJob?.isActive == true) return
        motionDetector.resetAll()
        crossCamLinker.reset()
        cooldownByKey.clear()
        activePersonTrackByCam.clear()
        inferenceTimeSamples.clear()
        _status.update {
            it.copy(
                isRunning = true,
                statusText = "Active — monitoring 360p feeds (~1 Hz alternating)"
            )
        }
        appendVerbose("global", "WATCH ON — dual-cam 360p alternating (~1 Hz), IMAGE-mode detector", VerboseDecisionLevel.INFO)
        ConnectionTraceLog.ok(TraceTag.SURV, "Home Surveillance started (360p-only, IMAGE-mode detector)")
        loopJob = scope.launch {
            val initialPrefs = credentialsStore.prewarm()
            val pruned = repository.pruneOldData(initialPrefs.survRetentionDays)
            if (pruned > 0) {
                ConnectionTraceLog.info(TraceTag.SURV, "Pruned $pruned expired events (>${initialPrefs.survRetentionDays}d)")
            }

            var turnIndex = 0
            while (isActive) {
                try {
                    val prefs = credentialsStore.prewarm()
                    val cameras = streamEngine.cameraStates.value
                    val eligible = cameras.filter { cam ->
                        val enabled = if (cam.id.lowercase().contains("ground")) prefs.survGroundEnabled else prefs.survMainEnabled
                        enabled && cam.connectionState == ConnectionState.LIVE && cam.activeQuality == StreamQuality.SD_360P
                    }
                    if (eligible.isEmpty()) {
                        _status.update {
                            it.copy(
                                activeCameraCount = 0,
                                statusText = if (cameras.any { c -> c.activeQuality == StreamQuality.UHD_2K }) {
                                    "Paused — 2K active (background Watch uses 360p)"
                                } else {
                                    "Waiting for live 360p camera stream…"
                                }
                            )
                        }
                        delay(1_000L)
                        continue
                    }

                    val cam = eligible[turnIndex % eligible.size]
                    // If foreground Live AI is actively processing this exact camera, skip duplicate capture
                    if (fgCameraId != cam.id || fgProducerJob?.isActive != true) {
                        val bmp = grabTextureBitmapSafe(cam.id, LIVE_BITMAP_W, LIVE_BITMAP_H)
                        if (bmp != null) {
                            processFrame(
                                cam = cam,
                                fullBmp = bmp,
                                prefs = prefs,
                                eligibleCount = eligible.size,
                                forceObjectDetect = false,
                                isForeground = false
                            )
                        }
                    }
                    turnIndex++
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    ConnectionTraceLog.warn(TraceTag.SURV, "Watch tick error: ${t.javaClass.simpleName}: ${t.message}")
                }
                delay(BG_TICK_INTERVAL_MS)
            }
        }
    }

    fun stopMonitoring() {
        loopJob?.cancel()
        loopJob = null
        activePersonTrackByCam.clear()
        _status.update {
            it.copy(
                isRunning = false,
                activeCameraCount = 0,
                statusText = "Stopped — tap Watch to monitor 360p feeds",
                overlaysByCamera = emptyMap()
            )
        }
        if (fgProducerJob?.isActive != true) {
            _liveOverlays.value = emptyMap()
        }
        appendVerbose("global", "WATCH OFF — background 360p surveillance stopped", VerboseDecisionLevel.INFO)
        ConnectionTraceLog.info(TraceTag.SURV, "Home Surveillance stopped")
    }

    /**
     * Activates/stops the adaptive foreground `Live AI` pipeline for the open camera in `CameraControl`.
     * Grabs downscaled `320x180` bitmaps (whether stream is `360p` or `2K`) via a `CONFLATED` channel
     * at ~4 fps (`250 ms` cadence) and counts dropped stale frames.
     */
    fun setForegroundLiveAi(cameraId: String?, enabled: Boolean) {
        if (!enabled || cameraId.isNullOrBlank()) {
            stopForegroundLiveAi()
            return
        }
        if (fgCameraId == cameraId && fgProducerJob?.isActive == true && fgConsumerJob?.isActive == true) {
            return
        }
        stopForegroundLiveAi()
        fgCameraId = cameraId
        droppedFrames.set(0L)
        hasPendingFrame.set(false)
        frameTimestampsByCam.remove(cameraId)
        fgFrameCounter.remove(cameraId)

        val channel = Channel<CapturedFrame>(capacity = Channel.CONFLATED)
        fgChannel = channel

        appendVerbose(cameraId, "LIVE AI ON ($cameraId) — 320x180 CONFLATED @ ~4 fps", VerboseDecisionLevel.INFO)

        fgConsumerJob = scope.launch {
            for (captured in channel) {
                hasPendingFrame.set(false)
                try {
                    val cam = streamEngine.cameraStates.value.firstOrNull { it.id == captured.cameraId }
                    if (cam == null || cam.connectionState != ConnectionState.LIVE) {
                        captured.bitmap.recycle()
                        continue
                    }
                    val prefs = credentialsStore.prewarm()
                    val count = (fgFrameCounter[cam.id] ?: 0) + 1
                    fgFrameCounter[cam.id] = count
                    // Run periodic detector refresh every 3rd frame so stationary people keep crisp boxes
                    val forceDetect = (count % 3 == 1)
                    processFrame(
                        cam = cam,
                        fullBmp = captured.bitmap,
                        prefs = prefs,
                        eligibleCount = if (_status.value.isRunning) 2 else 1,
                        forceObjectDetect = forceDetect,
                        isForeground = true
                    )
                } catch (ce: CancellationException) {
                    runCatching { captured.bitmap.recycle() }
                    throw ce
                } catch (t: Throwable) {
                    runCatching { captured.bitmap.recycle() }
                    ConnectionTraceLog.warn(TraceTag.SURV, "Live AI error: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }

        fgProducerJob = scope.launch {
            while (isActive && fgCameraId == cameraId) {
                val cam = streamEngine.cameraStates.value.firstOrNull { it.id == cameraId }
                if (cam != null && cam.connectionState == ConnectionState.LIVE) {
                    val bmp = grabTextureBitmapSafe(cameraId, LIVE_BITMAP_W, LIVE_BITMAP_H)
                    if (bmp != null) {
                        if (hasPendingFrame.getAndSet(true)) {
                            // Stale queued frame is about to be conflated/dropped
                            droppedFrames.incrementAndGet()
                        }
                        val res = channel.trySend(CapturedFrame(cameraId, bmp, System.currentTimeMillis()))
                        if (!res.isSuccess) {
                            bmp.recycle()
                            hasPendingFrame.set(false)
                        }
                    }
                }
                delay(FG_CAPTURE_INTERVAL_MS)
            }
        }
    }

    fun stopForegroundLiveAi() {
        val prevCam = fgCameraId
        fgCameraId = null
        fgProducerJob?.cancel()
        fgProducerJob = null
        fgConsumerJob?.cancel()
        fgConsumerJob = null
        fgChannel?.close()
        fgChannel = null
        hasPendingFrame.set(false)
        if (prevCam != null && !_status.value.isRunning) {
            _liveOverlays.update { it - prevCam }
        }
    }

    fun clearVerboseLogs() {
        _verboseLogs.value = emptyList()
    }

    private suspend fun processFrame(
        cam: CameraDeviceState,
        fullBmp: Bitmap,
        prefs: MiCamPreferences,
        eligibleCount: Int,
        forceObjectDetect: Boolean,
        isForeground: Boolean
    ) {
        val nowMs = System.currentTimeMillis()
        val camKey = cam.did.ifBlank { cam.id }
        val camLabel = formatTitleCaseCameraName(cam.displayName)
        val threshold = prefs.survConfidenceThreshold

        // Record rolling active FPS for this camera
        val fpsDeque = frameTimestampsByCam.getOrPut(cam.id) { ArrayDeque() }
        val activeFps = synchronized(fpsDeque) {
            fpsDeque.addLast(nowMs)
            while (fpsDeque.isNotEmpty() && nowMs - fpsDeque.first() > 2_000L) {
                fpsDeque.removeFirst()
            }
            if (fpsDeque.size <= 1) 0f else {
                val spanSec = ((nowMs - fpsDeque.first()).coerceAtLeast(250L)) / 1000f
                (fpsDeque.size - 1) / spanSec
            }
        }

        val smallBmp = Bitmap.createScaledBitmap(fullBmp, MotionDetector.GRID_W, MotionDetector.GRID_H, false)
        val smallPixels = IntArray(MotionDetector.GRID_W * MotionDetector.GRID_H)
        try {
            smallBmp.getPixels(smallPixels, 0, MotionDetector.GRID_W, 0, 0, MotionDetector.GRID_W, MotionDetector.GRID_H)
        } finally {
            smallBmp.recycle()
        }

        val zoneMasks = ZoneAndCoordMapper.decodeZoneMasks(prefs.survZoneMasksJson)
        val camMask = zoneMasks[cam.id] ?: zoneMasks[camKey] ?: emptySet()
        val aliasesMap = ZoneAndCoordMapper.decodeZoneAliases(prefs.survZoneAliasesJson)
        val camAliases = aliasesMap[cam.id] ?: aliasesMap[camKey] ?: ZoneAndCoordMapper.defaultAliasesFor(cam.id)

        val motion = motionDetector.analyzeArgb(
            cameraKey = camKey,
            argbPixels = smallPixels,
            sensitivity = prefs.survMotionSensitivity,
            maskedZones3x3 = camMask
        )

        if (motion.maskedHits > 0 && nowMs - lastMaskedLogMs > 4_000L) {
            lastMaskedLogMs = nowMs
            appendVerbose(
                cam.id,
                "MASKED ${motion.maskedHits} cell(s) (timestamp/zone mask ignored)",
                VerboseDecisionLevel.SKIP
            )
        }

        if (motion.globalLuminanceFlip) {
            fullBmp.recycle()
            val sign = if (motion.meanLumaDelta >= 0f) "+" else ""
            val lumaPct = ((motion.meanLumaDelta / 255f) * 100f).toInt()
            val line = "IR_FLASH suppressed (lumaΔ=$sign$lumaPct%, raw=${motion.motionPct.toInt()}%)"
            appendVerbose(cam.id, line, VerboseDecisionLevel.SUPPRESSED)
            ConnectionTraceLog.info(TraceTag.SURV, "$camLabel: $line")
            val hud = formatVerboseHud(0L, activeFps, 0f, 0, emptyList(), "IR_FLASH")
            emitLiveOverlay(
                LiveOverlayState(
                    cameraId = cam.id,
                    cameraDid = camKey,
                    cameraLabel = camLabel,
                    timestampMs = nowMs,
                    motionPct = 0f,
                    clusterCount = 0,
                    motionBoxes = emptyList(),
                    motionCentroids = emptyList(),
                    detections = emptyList(),
                    inferenceMs = 0L,
                    activeFps = activeFps,
                    droppedFrames = droppedFrames.get(),
                    threshold = threshold,
                    irSuppressed = true,
                    verboseHudLine = hud
                )
            )
            updateMotionReadout(cam.id, 0f, eligibleCount, nowMs, "IR flip ignored")
            return
        }

        val motionBoxes = motion.clusters.map { it.box }
        val motionCentroids = motion.clusters.map { it.centroid }

        val shouldRunDetector = motion.triggered || forceObjectDetect
        if (!shouldRunDetector) {
            fullBmp.recycle()
            activePersonTrackByCam[camKey]?.let { track ->
                if (nowMs - track.lastSeenMs > 15_000L) {
                    activePersonTrackByCam.remove(camKey)
                }
            }
            val hud = formatVerboseHud(
                infMs = 0L,
                fps = activeFps,
                motionPct = motion.motionPct,
                clusters = motion.clusterCount,
                dets = emptyList(),
                extra = if (motion.motionPct > 0.2f) "below gate" else "quiet"
            )
            emitLiveOverlay(
                LiveOverlayState(
                    cameraId = cam.id,
                    cameraDid = camKey,
                    cameraLabel = camLabel,
                    timestampMs = nowMs,
                    motionPct = motion.motionPct,
                    clusterCount = motion.clusterCount,
                    motionBoxes = motionBoxes,
                    motionCentroids = motionCentroids,
                    detections = emptyList(),
                    inferenceMs = 0L,
                    activeFps = activeFps,
                    droppedFrames = droppedFrames.get(),
                    threshold = threshold,
                    verboseHudLine = hud
                )
            )
            updateMotionReadout(cam.id, motion.motionPct, eligibleCount, nowMs, null)
            return
        }

        if (motion.triggered) {
            _status.update { it.copy(totalMotionTriggers = it.totalMotionTriggers + 1) }
            val bestBox = motion.bbox?.let {
                String.format(Locale.US, "[%.2f,%.2f–%.2f,%.2f]", it.x1, it.y1, it.x2, it.y2)
            } ?: "none"
            val bestZone = motion.bbox?.let { ZoneAndCoordMapper.zoneNameForBox(it, camAliases) } ?: "-"
            appendVerbose(
                cam.id,
                "MOTION ${String.format(Locale.US, "%.1f", motion.motionPct)}% c=${motion.clusterCount} best=$bestBox zone=$bestZone -> wake T2",
                VerboseDecisionLevel.MOTION
            )
        }

        // Wake shared Tier-2 MediaPipe ObjectDetector (single-flight Mutex, IMAGE mode)
        val enabledCats = ZoneAndCoordMapper.decodeCocoCategories(prefs.survCocoCategoriesJson)
        val modelReady = detector.modelStatus.value.state == SurveillanceModelState.READY
        val (rawDetections, infMs) = if (modelReady) {
            detector.detect(fullBmp, scoreThreshold = threshold)
        } else {
            emptyList<SurveillanceDetection>() to 0L
        }

        if (infMs > 0L) {
            inferenceTimeSamples.addLast(infMs)
            while (inferenceTimeSamples.size > 12) inferenceTimeSamples.removeFirst()
        }

        val matchingObjects = rawDetections.filter { det ->
            val cat = det.category
            val catAllowed = cat != null && cat in enabledCats
            catAllowed && !ZoneAndCoordMapper.isBoxMasked(det.bbox, camMask)
        }

        val legacyOverlay = SurveillanceLiveOverlay(
            cameraId = cam.id,
            cameraDid = camKey,
            cameraLabel = camLabel,
            timestampMs = nowMs,
            motionPct = motion.motionPct,
            detections = matchingObjects
        )

        val cooldownMs = prefs.survCooldownSec.coerceIn(5, 180) * 1000L
        var emittedAnyObject = false
        var lastCaption: String? = null
        var isLoitering = false

        try {
            if (matchingObjects.isNotEmpty()) {
                val top = matchingObjects.maxByOrNull { it.confidence }!!
                val topZone = ZoneAndCoordMapper.zoneNameForBox(top.bbox, camAliases)
                val cdKey = "$camKey|${top.label}"
                val lastEmit = cooldownByKey[cdKey] ?: 0L
                val remainingCdSec = ((cooldownMs - (nowMs - lastEmit)) / 1000L).coerceAtLeast(0L)

                if (top.label == "person") {
                    isLoitering = handlePersonLoitering(camKey, camLabel, top, camAliases, prefs, nowMs, fullBmp)
                }

                if (nowMs - lastEmit >= cooldownMs) {
                    cooldownByKey[cdKey] = nowMs
                    emittedAnyObject = true
                    val snapPath = repository.saveSnapshotJpeg(cam.id, nowMs, fullBmp)
                    val caption = ZoneAndCoordMapper.formatPinpointCaption(
                        cameraName = camLabel,
                        label = top.label,
                        confidence = top.confidence,
                        zoneName = topZone,
                        box = top.bbox,
                        timestampMs = nowMs
                    )
                    lastCaption = caption
                    val matchedClip = repository.findMatchingRdtClip(cam.id, nowMs)
                    val eventId = "ev_${nowMs}_${UUID.randomUUID().toString().take(6)}"
                    val entity = SurveillanceEventEntity(
                        id = eventId,
                        cameraDid = camKey,
                        timestampMs = nowMs,
                        kind = SurveillanceKind.OBJECT.name,
                        label = top.label,
                        confidence = top.confidence,
                        bboxNormJson = ZoneAndCoordMapper.encodeBoxJson(top.bbox),
                        motionCentroidJson = ZoneAndCoordMapper.encodePointJson(motion.centroid),
                        zoneName = topZone,
                        snapshotPath = snapPath,
                        durationSec = 1,
                        linkedRdtClipTs = matchedClip?.rdtStartSec
                    )
                    repository.saveEvent(entity)
                    _status.update {
                        it.copy(
                            totalObjectEvents = it.totalObjectEvents + 1,
                            lastAlertCameraId = cam.id,
                            lastAlertCaption = caption,
                            lastAlertMs = nowMs
                        )
                    }
                    appendVerbose(
                        cam.id,
                        "T2 ${top.label}(${String.format(Locale.US, "%.2f", top.confidence)}) <$topZone> PASS (thr=${String.format(Locale.US, "%.2f", threshold)}, cd=ok, ${infMs}ms)",
                        VerboseDecisionLevel.PASS
                    )
                    ConnectionTraceLog.ok(TraceTag.SURV, caption)

                    if (top.label == "person") {
                        activePersonTrackByCam[camKey] = ActivePersonTrack(eventId, nowMs, nowMs, false)
                        val link = crossCamLinker.recordPersonSighting(
                            CrossCamLinker.PersonSighting(eventId, camKey, camLabel, topZone, nowMs)
                        )
                        if (link != null) {
                            crossCamAlertUntilMs[cam.id] = nowMs + 10_000L
                            emitCrossCamEvent(link, camKey, cam.id, topZone, snapPath, nowMs)
                        }
                    }

                    if (top.category == CocoCategory.PEOPLE || top.category == CocoCategory.PETS) {
                        scope.launch {
                            telegramForwarder.sendAlertIfConfigured(cam.id, caption, File(snapPath))
                        }
                    }

                    maybeRunAutoTag(entity, camLabel, prefs, nowMs)
                } else if (motion.triggered || isForeground) {
                    appendVerbose(
                        cam.id,
                        "SKIP ${top.label}(${String.format(Locale.US, "%.2f", top.confidence)}) cooldown (${remainingCdSec}s left)",
                        VerboseDecisionLevel.SKIP
                    )
                }
            } else if (motion.triggered) {
                val cdKey = "$camKey|motion"
                val lastEmit = cooldownByKey[cdKey] ?: 0L
                val remainingCdSec = ((cooldownMs - (nowMs - lastEmit)) / 1000L).coerceAtLeast(0L)
                val box = motion.bbox ?: NormBox(0f, 0f, 1f, 1f)
                val zoneName = ZoneAndCoordMapper.zoneNameForBox(box, camAliases)
                if (nowMs - lastEmit >= cooldownMs) {
                    cooldownByKey[cdKey] = nowMs
                    val snapPath = repository.saveSnapshotJpeg(cam.id, nowMs, fullBmp)
                    val caption = ZoneAndCoordMapper.formatPinpointCaption(
                        cameraName = camLabel,
                        label = "motion",
                        confidence = (motion.motionPct / 25f).coerceIn(0.25f, 0.99f),
                        zoneName = zoneName,
                        box = box,
                        timestampMs = nowMs
                    )
                    lastCaption = caption
                    val matchedClip = repository.findMatchingRdtClip(cam.id, nowMs)
                    val eventId = "mv_${nowMs}_${UUID.randomUUID().toString().take(6)}"
                    repository.saveEvent(
                        SurveillanceEventEntity(
                            id = eventId,
                            cameraDid = camKey,
                            timestampMs = nowMs,
                            kind = SurveillanceKind.MOTION.name,
                            label = "motion",
                            confidence = (motion.motionPct / 25f).coerceIn(0.25f, 0.99f),
                            bboxNormJson = ZoneAndCoordMapper.encodeBoxJson(box),
                            motionCentroidJson = ZoneAndCoordMapper.encodePointJson(motion.centroid),
                            zoneName = zoneName,
                            snapshotPath = snapPath,
                            durationSec = 1,
                            linkedRdtClipTs = matchedClip?.rdtStartSec
                        )
                    )
                    _status.update {
                        it.copy(
                            lastAlertCameraId = cam.id,
                            lastAlertCaption = caption,
                            lastAlertMs = nowMs
                        )
                    }
                    appendVerbose(
                        cam.id,
                        "T1 motion(${String.format(Locale.US, "%.1f", motion.motionPct)}%) c=${motion.clusterCount} <$zoneName> PASS (${infMs}ms)",
                        VerboseDecisionLevel.PASS
                    )
                    ConnectionTraceLog.info(TraceTag.SURV, "$camLabel motion ${String.format(Locale.US, "%.1f", motion.motionPct)}% in $zoneName")
                } else {
                    appendVerbose(
                        cam.id,
                        "SKIP motion(${String.format(Locale.US, "%.1f", motion.motionPct)}%) cooldown (${remainingCdSec}s left)",
                        VerboseDecisionLevel.SKIP
                    )
                }
            }
        } finally {
            fullBmp.recycle()
        }

        val crossCamActive = (crossCamAlertUntilMs[cam.id] ?: 0L) > nowMs
        val hudLine = formatVerboseHud(
            infMs = infMs,
            fps = activeFps,
            motionPct = motion.motionPct,
            clusters = motion.clusterCount,
            dets = matchingObjects,
            extra = matchingObjects.maxByOrNull { it.confidence }?.let {
                ZoneAndCoordMapper.zoneNameForBox(it.bbox, camAliases)
            } ?: if (modelReady) "" else "no model"
        )
        emitLiveOverlay(
            LiveOverlayState(
                cameraId = cam.id,
                cameraDid = camKey,
                cameraLabel = camLabel,
                timestampMs = nowMs,
                motionPct = motion.motionPct,
                clusterCount = motion.clusterCount,
                motionBoxes = motionBoxes,
                motionCentroids = motionCentroids,
                detections = matchingObjects,
                inferenceMs = infMs,
                activeFps = activeFps,
                droppedFrames = droppedFrames.get(),
                threshold = threshold,
                irSuppressed = false,
                loiteringActive = isLoitering,
                crossCamActive = crossCamActive,
                verboseHudLine = hudLine
            )
        )

        val avgInf = if (inferenceTimeSamples.isNotEmpty()) inferenceTimeSamples.average().toLong() else 0L
        _status.update { prev ->
            prev.copy(
                activeCameraCount = eligibleCount,
                lastTickMs = nowMs,
                groundMotionPct = if (cam.id.lowercase().contains("ground")) motion.motionPct else prev.groundMotionPct,
                mainMotionPct = if (cam.id.lowercase().contains("main")) motion.motionPct else prev.mainMotionPct,
                avgInferenceMs = avgInf,
                lastInferenceLabel = when {
                    matchingObjects.isNotEmpty() -> "${matchingObjects.first().label} (${(matchingObjects.first().confidence * 100).toInt()}%)"
                    modelReady -> "Motion (${String.format(Locale.US, "%.1f", motion.motionPct)}%)"
                    else -> "Motion-only (download model for objects)"
                },
                lastAlertCaption = lastCaption ?: prev.lastAlertCaption,
                statusText = if (emittedAnyObject) "Active • Event logged on $camLabel" else "Active • Monitoring $eligibleCount 360p stream(s)",
                overlaysByCamera = prev.overlaysByCamera + (cam.id to legacyOverlay)
            )
        }
    }

    private fun formatVerboseHud(
        infMs: Long,
        fps: Float,
        motionPct: Float,
        clusters: Int,
        dets: List<SurveillanceDetection>,
        extra: String
    ): String {
        val top = dets.maxByOrNull { it.confidence }
        val detPart = if (top != null) {
            val b = top.bbox
            String.format(
                Locale.US,
                "%s %.2f [%.2f,%.2f–%.2f,%.2f]",
                top.label, top.confidence, b.x1, b.y1, b.x2, b.y2
            )
        } else {
            "none"
        }
        val base = String.format(
            Locale.US,
            "AI %dms · %.1fHz · M:%.1f%%(%dc) · %s",
            infMs, fps, motionPct, clusters, detPart
        )
        return if (extra.isNotBlank()) "$base $extra" else base
    }

    private fun emitLiveOverlay(overlay: LiveOverlayState) {
        _liveOverlays.update { prev -> prev + (overlay.cameraId to overlay) }
    }

    private fun appendVerbose(cameraId: String, message: String, level: VerboseDecisionLevel) {
        val now = System.currentTimeMillis()
        val fmt = SimpleDateFormat("HH:mm:ss.S", Locale.US).apply { timeZone = IST_TZ }
        val stamp = fmt.format(Date(now)).take(10)
        val entry = VerboseDecisionEntry(
            id = verboseIdGen.getAndIncrement(),
            timestampMs = now,
            cameraId = cameraId,
            line = "$stamp · $message",
            level = level
        )
        _verboseLogs.update { prev ->
            val next = ArrayList<VerboseDecisionEntry>(minOf(prev.size + 1, MAX_VERBOSE_LINES))
            next.add(entry)
            val limit = MAX_VERBOSE_LINES - 1
            for (i in 0 until minOf(prev.size, limit)) next.add(prev[i])
            next
        }
    }

    private suspend fun handlePersonLoitering(
        camKey: String,
        camLabel: String,
        person: SurveillanceDetection,
        aliases: List<String>,
        prefs: MiCamPreferences,
        nowMs: Long,
        bmp: Bitmap
    ): Boolean {
        if (!prefs.survLoiteringEnabled) return false
        val track = activePersonTrackByCam[camKey] ?: return false
        if (nowMs - track.lastSeenMs > 15_000L) {
            activePersonTrackByCam.remove(camKey)
            return false
        }
        track.lastSeenMs = nowMs
        val elapsedSec = ((nowMs - track.startedMs) / 1000L).toInt().coerceAtLeast(1)
        repository.updateEventDuration(track.eventId, elapsedSec)
        val loiteringNow = elapsedSec >= prefs.survLoiteringSec.coerceIn(15, 300)
        if (!track.alertedLoiter && loiteringNow) {
            track.alertedLoiter = true
            val zoneName = ZoneAndCoordMapper.zoneNameForBox(person.bbox, aliases)
            val snapPath = repository.saveSnapshotJpeg(camKey, nowMs, bmp)
            val msg = "$camLabel · Loitering (${elapsedSec}s) · $zoneName · ${ZoneAndCoordMapper.formatTimeIst(nowMs)}"
            appendVerbose(camKey, "LOITER alert ${elapsedSec}s <$zoneName>", VerboseDecisionLevel.PASS)
            ConnectionTraceLog.warn(TraceTag.SURV, msg)
            scope.launch {
                telegramForwarder.sendAlertIfConfigured(camKey, msg, File(snapPath))
            }
        }
        return loiteringNow
    }

    private suspend fun emitCrossCamEvent(
        link: CrossCamLinker.CrossCamLink,
        secondCamDid: String,
        secondCamId: String,
        secondZone: String,
        snapshotPath: String,
        nowMs: Long
    ) {
        val crossId = "xc_${nowMs}_${UUID.randomUUID().toString().take(6)}"
        repository.saveEvent(
            SurveillanceEventEntity(
                id = crossId,
                cameraDid = secondCamDid,
                timestampMs = nowMs,
                kind = SurveillanceKind.CROSS_CAM.name,
                label = link.summaryLabel,
                confidence = 0.99f,
                bboxNormJson = "",
                motionCentroidJson = "",
                zoneName = secondZone,
                snapshotPath = snapshotPath,
                durationSec = link.deltaSec,
                linkedEventId = link.firstEvent.eventId
            )
        )
        repository.updateEventLink(link.firstEvent.eventId, crossId)
        repository.updateEventLink(link.secondEvent.eventId, crossId)
        _status.update {
            it.copy(
                totalCrossCamLinks = it.totalCrossCamLinks + 1,
                lastAlertCameraId = secondCamId,
                lastAlertCaption = "Cross-Cam · ${link.summaryLabel}",
                lastAlertMs = nowMs
            )
        }
        appendVerbose(secondCamId, "CROSS_CAM linked: ${link.summaryLabel}", VerboseDecisionLevel.PASS)
        ConnectionTraceLog.ok(TraceTag.SURV, "CROSS_CAM: ${link.summaryLabel}")
    }

    private fun maybeRunAutoTag(
        event: SurveillanceEventEntity,
        camLabel: String,
        prefs: MiCamPreferences,
        nowMs: Long
    ) {
        if (!prefs.geminiAutoTagEnabled || prefs.geminiApiKey.isBlank()) return
        if (prefs.geminiAutoTagPersonOnly && !event.label.equals("person", ignoreCase = true)) return
        val tagCooldownMs = prefs.geminiAutoTagCooldownSec.coerceAtLeast(60) * 1000L
        if (nowMs - lastAutoTagMs < tagCooldownMs) return

        val check = quotaGuard.canMakeRequest(
            storedCount = prefs.geminiUsageCount,
            storedWindowKey = prefs.geminiUsageWindowKey,
            dailyCap = prefs.geminiDailyRpdCap,
            minSpacingSec = prefs.geminiMinSpacingSec,
            lastQuotaError = prefs.geminiLastQuotaError,
            nowMs = nowMs
        )
        if (check !is GeminiQuotaGuard.CheckResult.Allowed) return

        lastAutoTagMs = nowMs
        quotaGuard.markRequestSent(nowMs)
        scope.launch {
            recordGeminiUsageAttempt(1)
            val res = geminiClient.tagEventSnapshot(
                apiKey = prefs.geminiApiKey,
                model = prefs.geminiModel,
                snapshotFile = File(event.snapshotPath),
                cameraName = camLabel,
                detectedLabel = event.label,
                zoneName = event.zoneName
            )
            res.onSuccess { tag ->
                repository.updateEventAiAnnotation(
                    eventId = event.id,
                    aiTag = tag.subject,
                    aiAction = tag.action,
                    aiSuspicious = tag.suspicious,
                    aiNote = tag.note
                )
            }.onFailure { err ->
                if (err is GeminiApiException && err.isRateLimited) {
                    markGeminiQuotaExhausted429()
                }
            }
        }
    }

    suspend fun recordGeminiUsageAttempt(callCount: Int) {
        val key = quotaGuard.currentWindowKey()
        credentialsStore.update { prev ->
            val current = quotaGuard.effectiveUsage(prev.geminiUsageCount, prev.geminiUsageWindowKey)
            prev.copy(
                geminiUsageCount = current + callCount.coerceAtLeast(1),
                geminiUsageWindowKey = key
            )
        }
    }

    suspend fun markGeminiQuotaExhausted429() {
        val key = quotaGuard.currentWindowKey()
        val resetLabel = quotaGuard.formatNextResetInIst()
        credentialsStore.update { prev ->
            prev.copy(
                geminiUsageWindowKey = key,
                geminiLastQuotaError = "HTTP 429 quota reached — auto calls paused until $resetLabel"
            )
        }
        ConnectionTraceLog.warn(TraceTag.AI, "HTTP 429 received — stopping automatic AI calls until $resetLabel")
    }

    suspend fun clearGeminiQuotaError() {
        credentialsStore.update { it.copy(geminiLastQuotaError = "") }
    }

    /**
     * Builds a concise structured event log covering selected camera scope + RDT 6 gaps >90s for AI digests.
     */
    suspend fun buildStructuredEventLog(
        startMs: Long,
        endMs: Long,
        cameraFilter: String = "BOTH"
    ): Pair<String, List<SurveillanceEventEntity>> {
        val filterDid = when (cameraFilter.uppercase()) {
            "BOTH", "ALL" -> null
            else -> streamEngine.cameraStates.value
                .firstOrNull { it.id.equals(cameraFilter, ignoreCase = true) || it.did == cameraFilter }
                ?.let { it.did.ifBlank { it.id } }
                ?: cameraFilter
        }
        val events = repository.getEventsInRange(startMs, endMs, filterDid)
        val sb = StringBuilder()
        if (events.isEmpty()) {
            sb.appendLine("No local surveillance events recorded in this interval.")
        } else {
            events.take(80).forEach { ev ->
                val t = ZoneAndCoordMapper.formatTimeIst(ev.timestampMs)
                val extra = listOfNotNull(
                    ev.aiTag?.let { "AI:$it" },
                    ev.aiAction,
                    if (ev.aiSuspicious) "SUSPICIOUS" else null,
                    if (ev.durationSec > 10) "${ev.durationSec}s" else null
                ).joinToString(", ")
                sb.appendLine("[$t] ${ev.cameraDid} | ${ev.kind} | ${ev.label} (${(ev.confidence * 100).toInt()}%) | zone=${ev.zoneName} | id=${ev.id}${if (extra.isNotBlank()) " | $extra" else ""}")
            }
        }
        for (camId in listOf("groundfloor", "mainfloor")) {
            if (filterDid != null && !camId.equals(cameraFilter, ignoreCase = true)) continue
            val gaps = repository.getRdtGapsInRange(camId, startMs, endMs)
            for (g in gaps) {
                val mins = ((g.gapEndMs - g.gapStartMs) / 60_000L).coerceAtLeast(1L)
                sb.appendLine("[GAP] $camId offline ${ZoneAndCoordMapper.formatTimeIst(g.gapStartMs)}–${ZoneAndCoordMapper.formatTimeIst(g.gapEndMs)} (${mins}m)")
            }
        }
        return sb.toString() to events
    }

    suspend fun generateCustomSummary(
        startMs: Long,
        endMs: Long,
        cameraFilter: String
    ): Result<SurveillanceSummaryEntity> = withContext(Dispatchers.IO) {
        val prefs = credentialsStore.prewarm()
        if (prefs.geminiApiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Add your Free-Tier Gemini API key in AI Settings first."))
        }
        val check = quotaGuard.canMakeRequest(
            prefs.geminiUsageCount,
            prefs.geminiUsageWindowKey,
            prefs.geminiDailyRpdCap,
            prefs.geminiMinSpacingSec,
            prefs.geminiLastQuotaError
        )
        if (check is GeminiQuotaGuard.CheckResult.Denied) {
            return@withContext Result.failure(IllegalStateException(check.reason))
        }
        val (logText, events) = buildStructuredEventLog(startMs, endMs, cameraFilter)
        val thumbs = events
            .filter { it.snapshotPath.isNotBlank() }
            .distinctBy { it.label + "|" + it.zoneName }
            .take(8)
            .map { File(it.snapshotPath) }
        val scopeLabel = "${ZoneAndCoordMapper.formatShortDateTimeIst(startMs)} – ${ZoneAndCoordMapper.formatShortDateTimeIst(endMs)} ($cameraFilter)"

        quotaGuard.markRequestSent()
        recordGeminiUsageAttempt(1)
        val res = geminiClient.generateSummary(
            apiKey = prefs.geminiApiKey,
            model = prefs.geminiModel,
            scopeTitle = scopeLabel,
            structuredEventLog = logText,
            thumbnailFiles = thumbs,
            maxThumbnails = 8
        )
        res.onFailure { err ->
            if (err is GeminiApiException && err.isRateLimited) markGeminiQuotaExhausted429()
        }.map { text ->
            val entity = SurveillanceSummaryEntity(
                id = "sum_custom_${System.currentTimeMillis()}",
                scope = "CUSTOM",
                startMs = startMs,
                endMs = endMs,
                cameraFilter = cameraFilter,
                summaryText = text,
                notableEventIdsJson = JSONArray(events.take(12).map { it.id }).toString(),
                modelUsed = prefs.geminiModel,
                createdAtMs = System.currentTimeMillis()
            )
            repository.saveSummary(entity)
            entity
        }
    }

    suspend fun queryEventsForTool(args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val camFilter = args.optString("camera").lowercase()
        val dateStr = args.optString("date").ifBlank { ZoneAndCoordMapper.formatDateKeyIst(System.currentTimeMillis()) }
        val startHhMm = args.optString("start_hhmm").ifBlank { "00:00" }
        val endHhMm = args.optString("end_hhmm").ifBlank { "23:59" }

        val cal = Calendar.getInstance(IST_TZ)
        val dParts = dateStr.split("-")
        val y = dParts.getOrNull(0)?.toIntOrNull() ?: cal.get(Calendar.YEAR)
        val m = (dParts.getOrNull(1)?.toIntOrNull() ?: (cal.get(Calendar.MONTH) + 1)) - 1
        val d = dParts.getOrNull(2)?.toIntOrNull() ?: cal.get(Calendar.DAY_OF_MONTH)

        val sh = startHhMm.substringBefore(":").toIntOrNull() ?: 0
        val sm = startHhMm.substringAfter(":", "0").toIntOrNull() ?: 0
        val eh = endHhMm.substringBefore(":").toIntOrNull() ?: 23
        val em = endHhMm.substringAfter(":", "59").toIntOrNull() ?: 59

        cal.clear()
        cal.set(y, m, d, sh.coerceIn(0, 23), sm.coerceIn(0, 59), 0)
        val startMs = cal.timeInMillis
        cal.set(y, m, d, eh.coerceIn(0, 23), em.coerceIn(0, 59), 59)
        val endMs = cal.timeInMillis

        val labelsFilter = mutableSetOf<String>()
        args.optJSONArray("labels")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i).lowercase().takeIf { it.isNotBlank() }?.let { labelsFilter.add(it) }
        }
        val kwFilter = mutableSetOf<String>()
        args.optJSONArray("keywords")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i).lowercase().takeIf { it.isNotBlank() }?.let { kwFilter.add(it) }
        }

        val rows = repository.getEventsInRange(startMs, endMs).filter { ev ->
            val matchCam = camFilter.isBlank() || camFilter == "both" || camFilter == "all" ||
                ev.cameraDid.lowercase().contains(camFilter)
            val matchLabel = labelsFilter.isEmpty() || labelsFilter.any { ev.label.lowercase().contains(it) || ev.kind.lowercase().contains(it) }
            val hay = "${ev.label} ${ev.zoneName} ${ev.aiTag.orEmpty()} ${ev.aiNote.orEmpty()}".lowercase()
            val matchKw = kwFilter.isEmpty() || kwFilter.any { hay.contains(it) }
            matchCam && matchLabel && matchKw
        }.take(40)

        val arr = JSONArray()
        rows.forEach { ev ->
            arr.put(
                JSONObject()
                    .put("id", ev.id)
                    .put("camera", ev.cameraDid)
                    .put("time_ist", ZoneAndCoordMapper.formatTimeIst(ev.timestampMs))
                    .put("kind", ev.kind)
                    .put("label", ev.label)
                    .put("confidence", ev.confidence.toDouble())
                    .put("zone", ev.zoneName)
                    .put("duration_sec", ev.durationSec)
                    .put("ai_suspicious", ev.aiSuspicious)
                    .put("ai_note", ev.aiNote.orEmpty())
            )
        }
        JSONObject().put("count", rows.size).put("events", arr)
    }

    private fun updateMotionReadout(
        cameraId: String,
        motionPct: Float,
        eligibleCount: Int,
        nowMs: Long,
        labelOverride: String?
    ) {
        _status.update { prev ->
            prev.copy(
                activeCameraCount = eligibleCount,
                lastTickMs = nowMs,
                groundMotionPct = if (cameraId.lowercase().contains("ground")) motionPct else prev.groundMotionPct,
                mainMotionPct = if (cameraId.lowercase().contains("main")) motionPct else prev.mainMotionPct,
                lastInferenceLabel = labelOverride ?: prev.lastInferenceLabel
            )
        }
    }

    private suspend fun grabTextureBitmapSafe(cameraId: String, width: Int, height: Int): Bitmap? =
        suspendCancellableCoroutine { cont ->
            mainHandler.post {
                val bmp = runCatching { streamEngine.captureFrameBitmap(cameraId, width, height) }.getOrNull()
                if (cont.isActive) cont.resume(bmp)
            }
        }

    companion object {
        private val IST_TZ: TimeZone = TimeZone.getTimeZone("Asia/Kolkata")
        private const val BG_TICK_INTERVAL_MS = 1_000L
        private const val FG_CAPTURE_INTERVAL_MS = 250L
        private const val LIVE_BITMAP_W = 320
        private const val LIVE_BITMAP_H = 180
        private const val MAX_VERBOSE_LINES = 40
    }
}
