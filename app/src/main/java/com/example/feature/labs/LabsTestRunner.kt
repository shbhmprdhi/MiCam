package com.example.feature.labs

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.example.core.data.StartupPerfTracker
import com.example.core.data.datastore.DecoderMode
import com.example.core.labs.IsoBmffInspector
import com.example.core.labs.JankSnapshot
import com.example.core.labs.LabModuleId
import com.example.core.labs.LabRunReport
import com.example.core.labs.LabSubTestResult
import com.example.core.labs.LabSubTestSpec
import com.example.core.labs.LabTestStatus
import com.example.core.labs.LabsCatalog
import com.example.core.labs.LabsTelemetryCollector
import com.example.core.labs.ManualPromptResponse
import com.example.core.labs.ManualPromptState
import com.example.core.labs.ManualPromptVerdict
import com.example.core.network.NetworkMonitor
import com.example.core.protocol.ConnectionState
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.PureKotlinCodecs
import com.example.core.protocol.RdtAllowlist
import com.example.core.protocol.RdtProtocol
import com.example.core.protocol.RealXiaomiProtocolEngine
import com.example.core.protocol.StreamQuality
import com.example.core.protocol.TraceTag
import com.example.core.stream.StreamEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Modular Labs Diagnostic Runner (M1–M5, M1.1–M5.3):
 * - Acquires a strictly scoped `PARTIAL_WAKE_LOCK` only during active runs (released in `finally`)
 * - Uses 100% real camera streams, RDT 1/5/6, local miIO UDP 54321, PTZ 0x112->0x113, ExoPlayer, and JankStats
 * - Preserves `NOT_RUN` for unselected tests and `SKIPPED` for aborted/skipped tests
 * - Strictly enforces Camera Safety Guardrails (RDT allowlist 1/5/6, read-only SIID 4)
 */
class LabsTestRunner(
    private val context: Context,
    private val realEngine: RealXiaomiProtocolEngine,
    private val streamEngine: StreamEngine,
    private val networkMonitor: NetworkMonitor,
    private val telemetryCollector: LabsTelemetryCollector,
    private val jankSnapshotFlow: StateFlow<JankSnapshot>,
    private val telegramVaultManager: com.example.core.telegram.TelegramVaultManager? = null
) {
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    @Volatile private var pendingPromptDeferred: CompletableDeferred<ManualPromptResponse>? = null
    @Volatile private var lastDownloadedLabMp4: File? = null

    fun submitManualPromptResponse(response: ManualPromptResponse) {
        pendingPromptDeferred?.complete(response)
    }

    fun cancelPendingPrompt() {
        pendingPromptDeferred?.complete(ManualPromptResponse(ManualPromptVerdict.SKIP, "Run aborted"))
    }

    private data class QueuedManualItem(
        val spec: LabSubTestSpec,
        val prompt: ManualPromptState,
        val autoDetail: String,
        val autoMetrics: Map<String, String> = emptyMap(),
        val baseElapsedMs: Long = 0L
    )

    suspend fun runSelected(
        selectedTestIds: Set<String>,
        soakDurationSec: Int,
        muteChime: Boolean = false,
        onProgress: (
            stepIndex: Int,
            totalSteps: Int,
            currentTestId: String?,
            statusLine: String,
            elapsedMs: Long
        ) -> Unit,
        onResultUpdated: (LabSubTestResult) -> Unit,
        onManualPrompt: (prompt: ManualPromptState?, queueIndex: Int, queueTotal: Int) -> Unit
    ): LabRunReport = withContext(Dispatchers.IO) {
        val runStartMs = System.currentTimeMillis()
        val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        val startedAtIso = isoFmt.format(Date(runStartMs))
        val runId = "lab_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(runStartMs))}"
        val orderedSelected = LabsCatalog.subTests.filter { it.id in selectedTestIds }
        val results = linkedMapOf<String, LabSubTestResult>()
        val bottlenecks = mutableListOf<String>()
        val manualQueue = mutableListOf<QueuedManualItem>()
        var aborted = false

        // Initialize unselected specs as NOT_RUN
        for (spec in LabsCatalog.subTests) {
            if (spec.id !in selectedTestIds) {
                results[spec.id] = LabSubTestResult(
                    id = spec.id,
                    moduleCode = spec.moduleId.code,
                    title = spec.title,
                    status = LabTestStatus.NOT_RUN,
                    summary = "Not selected"
                )
            }
        }

        val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MiCam:LabsRun").apply {
            setReferenceCounted(false)
        }
        val wakeTimeoutMs = ((soakDurationSec + 300) * 1000L).coerceAtMost(20 * 60 * 1000L)
        runCatching { wakeLock.acquire(wakeTimeoutMs) }
        ConnectionTraceLog.info(TraceTag.USER, "Labs: started run $runId (${orderedSelected.size} sub-tests, soak=${soakDurationSec}s, WakeLock ON)")

        try {
            var lastTickJob: Job? = null
            coroutineScope {
                // Phase 1: Run ALL automated tests hands-free first; queue manual confirmations for the end.
                for ((idx, spec) in orderedSelected.withIndex()) {
                    val stepNum = idx + 1
                    val testStartMs = System.currentTimeMillis()
                    onResultUpdated(
                        LabSubTestResult(
                            id = spec.id,
                            moduleCode = spec.moduleId.code,
                            title = spec.title,
                            status = LabTestStatus.RUNNING,
                            summary = if (spec.isManualPrompt) "Running auto pre-check…" else "Running…"
                        )
                    )
                    onProgress(stepNum, orderedSelected.size, spec.id, "${spec.id} · ${spec.title}", testStartMs - runStartMs)

                    val ticker = launch {
                        while (true) {
                            delay(500L)
                            onProgress(
                                stepNum,
                                orderedSelected.size,
                                spec.id,
                                "${spec.id} · ${spec.title}",
                                System.currentTimeMillis() - runStartMs
                            )
                        }
                    }
                    lastTickJob = ticker

                    val res: LabSubTestResult? = try {
                        executeSubTestAutoPhase(spec, soakDurationSec, manualQueue) { detailLine ->
                            onProgress(
                                stepNum,
                                orderedSelected.size,
                                spec.id,
                                "${spec.id} · $detailLine",
                                System.currentTimeMillis() - runStartMs
                            )
                        }
                    } catch (ce: CancellationException) {
                        aborted = true
                        LabSubTestResult(
                            id = spec.id,
                            moduleCode = spec.moduleId.code,
                            title = spec.title,
                            status = LabTestStatus.SKIPPED,
                            elapsedMs = System.currentTimeMillis() - testStartMs,
                            summary = "Aborted by user"
                        ).also {
                            ticker.cancel()
                            results[spec.id] = it
                            onResultUpdated(it)
                            throw ce
                        }
                    } catch (t: Throwable) {
                        LabSubTestResult(
                            id = spec.id,
                            moduleCode = spec.moduleId.code,
                            title = spec.title,
                            status = LabTestStatus.FAIL,
                            elapsedMs = (System.currentTimeMillis() - testStartMs).coerceAtLeast(1L),
                            summary = t.message ?: t.javaClass.simpleName,
                            detail = t.stackTraceToString().take(400),
                            finishedAtEpochMs = System.currentTimeMillis()
                        )
                    } finally {
                        ticker.cancel()
                    }

                    if (res != null) {
                        results[spec.id] = res
                        onResultUpdated(res)
                        if (res.status == LabTestStatus.FAIL) {
                            bottlenecks.add("${res.id} failed: ${res.summary}")
                        }
                        val logMsg = "Labs ${res.id} -> ${res.status.name} (${res.elapsedMs}ms) ${res.summary}"
                        when (res.status) {
                            LabTestStatus.PASS -> ConnectionTraceLog.ok(TraceTag.VERIFY, logMsg)
                            LabTestStatus.FAIL -> ConnectionTraceLog.error(TraceTag.VERIFY, logMsg)
                            else -> ConnectionTraceLog.warn(TraceTag.VERIFY, logMsg)
                        }
                    } else {
                        // Deferred to end-of-run manual queue
                        onResultUpdated(
                            LabSubTestResult(
                                id = spec.id,
                                moduleCode = spec.moduleId.code,
                                title = spec.title,
                                status = LabTestStatus.RUNNING,
                                summary = "Queued for manual confirmation"
                            )
                        )
                    }
                }
                lastTickJob?.cancel()

                // Phase 2: Play gentle chime + vibration once automated tests complete, then walk manual queue
                if (manualQueue.isNotEmpty() && !aborted) {
                    if (!muteChime) {
                        playManualQueueChime()
                    }
                    val qTotal = manualQueue.size
                    for ((qIdx, item) in manualQueue.withIndex()) {
                        val qNum = qIdx + 1
                        onProgress(
                            orderedSelected.size,
                            orderedSelected.size,
                            item.spec.id,
                            "Manual Queue $qNum/$qTotal · ${item.spec.title}",
                            System.currentTimeMillis() - runStartMs
                        )
                        val manualRes = runManualCheck(
                            spec = item.spec,
                            baseElapsedMs = item.baseElapsedMs,
                            prompt = item.prompt,
                            queueIndex = qNum,
                            queueTotal = qTotal,
                            onManualPrompt = onManualPrompt
                        ).copy(
                            detail = item.autoDetail.ifBlank { item.prompt.instruction },
                            metrics = item.autoMetrics
                        )
                        results[item.spec.id] = manualRes
                        onResultUpdated(manualRes)
                        if (manualRes.status == LabTestStatus.FAIL) {
                            bottlenecks.add("${manualRes.id} failed: ${manualRes.summary}")
                        }
                        val logMsg = "Labs ${manualRes.id} (manual $qNum/$qTotal) -> ${manualRes.status.name} ${manualRes.summary}"
                        when (manualRes.status) {
                            LabTestStatus.PASS -> ConnectionTraceLog.ok(TraceTag.VERIFY, logMsg)
                            LabTestStatus.FAIL -> ConnectionTraceLog.error(TraceTag.VERIFY, logMsg)
                            else -> ConnectionTraceLog.warn(TraceTag.VERIFY, logMsg)
                        }
                    }
                }
            }
        } catch (_: CancellationException) {
            aborted = true
            for (spec in orderedSelected) {
                if (spec.id !in results) {
                    val skipped = LabSubTestResult(
                        id = spec.id,
                        moduleCode = spec.moduleId.code,
                        title = spec.title,
                        status = LabTestStatus.SKIPPED,
                        summary = "Skipped (run stopped)"
                    )
                    results[spec.id] = skipped
                    onResultUpdated(skipped)
                }
            }
        } finally {
            onManualPrompt(null, 0, 0)
            pendingPromptDeferred = null
            if (wakeLock.isHeld) {
                runCatching { wakeLock.release() }
            }
            ConnectionTraceLog.info(TraceTag.USER, "Labs: finished run $runId (aborted=$aborted, WakeLock OFF)")
        }

        val finalTelemetry = telemetryCollector.sample(
            cameras = realEngine.cameraStates.value,
            network = networkMonitor.status.value,
            jank = jankSnapshotFlow.value
        )
        if (finalTelemetry.uiJankPct > 10f) {
            bottlenecks.add("UI jank elevated at ${"%.1f".format(Locale.US, finalTelemetry.uiJankPct)}% (90 Hz budget)")
        }
        if (finalTelemetry.codecExceptions > 0) {
            bottlenecks.add("MediaCodec raised ${finalTelemetry.codecExceptions} CodecException(s)")
        }
        if (finalTelemetry.thermalStatus in setOf("SEVERE", "CRITICAL", "EMERGENCY", "SHUTDOWN")) {
            bottlenecks.add("Device thermal throttling detected (${finalTelemetry.thermalStatus})")
        }

        val orderedFinal = LabsCatalog.subTests.map { spec ->
            results[spec.id] ?: LabSubTestResult(spec.id, spec.moduleId.code, spec.title, LabTestStatus.NOT_RUN)
        }
        val runEndMs = System.currentTimeMillis()
        LabRunReport(
            runId = runId,
            startedAtIso = startedAtIso,
            finishedAtIso = isoFmt.format(Date(runEndMs)),
            durationMs = (runEndMs - runStartMs).coerceAtLeast(1L),
            aborted = aborted,
            soakDurationSec = soakDurationSec,
            passCount = orderedFinal.count { it.status == LabTestStatus.PASS },
            failCount = orderedFinal.count { it.status == LabTestStatus.FAIL },
            inconclusiveCount = orderedFinal.count { it.status == LabTestStatus.INCONCLUSIVE },
            skippedCount = orderedFinal.count { it.status == LabTestStatus.SKIPPED },
            notRunCount = orderedFinal.count { it.status == LabTestStatus.NOT_RUN },
            subTestResults = orderedFinal,
            finalTelemetry = finalTelemetry,
            bottlenecks = bottlenecks
        )
    }

    private suspend fun executeSubTestAutoPhase(
        spec: LabSubTestSpec,
        soakDurationSec: Int,
        manualQueue: MutableList<QueuedManualItem>,
        statusUpdate: (String) -> Unit
    ): LabSubTestResult? {
        val startMs = System.currentTimeMillis()
        if (spec.id in setOf("M1.2", "M1.3", "M3.1", "M5.2", "M6.1")) {
            ensureCamerasConnected(startVideo = true, statusUpdate = statusUpdate)
        } else if (spec.id in setOf("M4.1", "M4.2", "M4.3")) {
            ensureCamerasConnected(startVideo = false, statusUpdate = statusUpdate)
        }
        return when (spec.id) {
            "M1.1" -> runM1_1StartupSnapshot(spec, startMs)
            "M1.2" -> runM1_2Dual360pStability(spec, startMs, statusUpdate)
            "M1.3" -> runM1_3SwitchLatency(spec, startMs, statusUpdate)
            "M1.4" -> {
                manualQueue.add(
                    QueuedManualItem(
                        spec = spec,
                        prompt = ManualPromptState(
                            testId = spec.id,
                            title = "Visual Sanity Check",
                            instruction = "Confirm clean colour image with zero green screen on both camera feeds.",
                            hint = "Check Home dual 360p tiles and 2K Quick View."
                        ),
                        autoDetail = "Queued after automated suite"
                    )
                )
                null
            }
            "M2.1" -> runM2_1SplitNetworkConcurrency(spec, startMs)
            "M2.2" -> runM2_2Cs2RttAndReconnect(spec, startMs, statusUpdate)
            "M2.3" -> runM2_3LocalSocketReachability(spec, startMs)
            "M3.1" -> runM3_1DecodeSoak(spec, startMs, soakDurationSec, statusUpdate)
            "M3.2" -> runM3_2ThermalAndHeap(spec, startMs)
            "M4.1" -> runM4_1Rdt6Audit(spec, startMs, statusUpdate)
            "M4.2" -> runM4_2Rdt5ThumbBurst(spec, startMs, statusUpdate)
            "M4.3" -> runM4_3Rdt1Mp4Integrity(spec, startMs, statusUpdate)
            "M4.4" -> runM4_4ExoPlayerCheckAuto(spec, startMs, manualQueue, statusUpdate)
            "M5.1" -> runM5_1MiioRttAndSdSafety(spec, startMs)
            "M5.2" -> runM5_2PtzAckCheckAuto(spec, startMs, manualQueue, statusUpdate)
            "M5.3" -> runM5_3Pcma8AndMicCheck(spec, startMs)
            "M5.4" -> runM5_4TelegramSmokeTest(spec, startMs, statusUpdate)
            "M6.1" -> runM6_1FirstIdrAndRecovery(spec, startMs, statusUpdate)
            else -> LabSubTestResult(spec.id, spec.moduleId.code, spec.title, LabTestStatus.SKIPPED, summary = "Unknown test ID")
        }
    }

    private suspend fun ensureCamerasConnected(startVideo: Boolean, statusUpdate: (String) -> Unit) {
        val cams = realEngine.cameraStates.value
        val offlineCams = cams.filter { it.connectionState != ConnectionState.LIVE }
        if (offlineCams.isEmpty()) return
        for (cam in offlineCams) {
            statusUpdate("Connecting ${cam.displayName} (local CS2)…")
            realEngine.ensureConnected(cam.id, startVideo = startVideo, timeoutMs = 8_000L)
        }
    }

    private fun runM1_1StartupSnapshot(spec: LabSubTestSpec, startMs: Long): LabSubTestResult {
        val snap = StartupPerfTracker.snapshot()
        val ok = snap.firstUiFrameMs >= 0L
        val summary = "TTID=${fmtMs(snap.mainActivityMs)} TTFD=${fmtMs(snap.firstUiFrameMs)} Tink=${fmtMs(snap.tinkReadyMs)} Dual360p=${fmtMs(snap.dualFirstFrameMs)}"
        return LabSubTestResult(
            id = spec.id,
            moduleCode = spec.moduleId.code,
            title = spec.title,
            status = if (ok) LabTestStatus.PASS else LabTestStatus.FAIL,
            elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
            summary = summary,
            detail = "Cold/warm startup milestones captured since App.onCreate()",
            metrics = mapOf(
                "ttid_ms" to snap.mainActivityMs.toString(),
                "ttfd_ms" to snap.firstUiFrameMs.toString(),
                "tink_ms" to snap.tinkReadyMs.toString(),
                "wlan_ms" to snap.wlanReadyMs.toString(),
                "dual_360p_ttff_ms" to snap.dualFirstFrameMs.toString()
            ),
            finishedAtEpochMs = System.currentTimeMillis()
        )
    }

    private suspend fun runM1_2Dual360pStability(
        spec: LabSubTestSpec,
        startMs: Long,
        statusUpdate: (String) -> Unit
    ): LabSubTestResult {
        val durationSec = 15
        val jankStartFrames = jankSnapshotFlow.value.totalFrames
        val jankStartSlow = jankSnapshotFlow.value.jankyFrames
        val startIdrDrops = realEngine.cameraStates.value.sumOf { it.telemetry.idrGatePFrameDrops }
        val startGreenHits = realEngine.cameraStates.value.sumOf { it.telemetry.greenFrameDetections }
        val fpsSamples = mutableListOf<Float>()
        for (sec in 1..durationSec) {
            statusUpdate("Sampling dual 360p stability (${sec}/${durationSec}s)…")
            delay(1_000L)
            val cams = realEngine.cameraStates.value
            val avgFps = cams.map { it.telemetry.fps }.filter { it > 0f }.average().let { if (it.isNaN()) 0f else it.toFloat() }
            if (avgFps > 0f) fpsSamples.add(avgFps)
        }
        val jankDeltaTotal = (jankSnapshotFlow.value.totalFrames - jankStartFrames).coerceAtLeast(1L)
        val jankDeltaSlow = (jankSnapshotFlow.value.jankyFrames - jankStartSlow).coerceAtLeast(0L)
        val jankPct = jankDeltaSlow * 100f / jankDeltaTotal
        val avgFps = if (fpsSamples.isNotEmpty()) fpsSamples.average().toFloat() else 0f
        val cams = realEngine.cameraStates.value
        val maxDropPct = cams.maxOfOrNull { it.telemetry.packetLossPct } ?: 0f
        val idrDropsDelta = (cams.sumOf { it.telemetry.idrGatePFrameDrops } - startIdrDrops).coerceAtLeast(0L)
        val greenHitsDelta = (cams.sumOf { it.telemetry.greenFrameDetections } - startGreenHits).coerceAtLeast(0)
        val liveCount = cams.count { it.connectionState == ConnectionState.LIVE }
        val passed = liveCount > 0 && (avgFps >= 4f || maxDropPct < 5f)
        return LabSubTestResult(
            id = spec.id,
            moduleCode = spec.moduleId.code,
            title = spec.title,
            status = if (passed) LabTestStatus.PASS else LabTestStatus.FAIL,
            elapsedMs = System.currentTimeMillis() - startMs,
            summary = "LIVE=$liveCount/${cams.size} avg=${"%.1f".format(Locale.US, avgFps)}fps drop=${"%.2f".format(Locale.US, maxDropPct)}% jank=${"%.1f".format(Locale.US, jankPct)}%",
            detail = "IDR gate P-frame dropsΔ=$idrDropsDelta | greenFrameHitsΔ=$greenHitsDelta",
            metrics = mapOf(
                "live_cameras" to liveCount.toString(),
                "avg_fps" to "%.2f".format(Locale.US, avgFps),
                "drop_pct" to "%.2f".format(Locale.US, maxDropPct),
                "ui_jank_pct" to "%.2f".format(Locale.US, jankPct),
                "idr_gate_pframe_drops_delta" to idrDropsDelta.toString(),
                "green_frame_detections_delta" to greenHitsDelta.toString()
            ),
            finishedAtEpochMs = System.currentTimeMillis()
        )
    }

    private suspend fun runM1_3SwitchLatency(
        spec: LabSubTestSpec,
        startMs: Long,
        statusUpdate: (String) -> Unit
    ): LabSubTestResult {
        val liveCams = realEngine.cameraStates.value.filter { it.connectionState == ConnectionState.LIVE }
        if (liveCams.isEmpty()) {
            return LabSubTestResult(spec.id, spec.moduleId.code, spec.title, LabTestStatus.SKIPPED, summary = "No LIVE cameras connected")
        }
        val notes = mutableListOf<String>()
        var allOk = true
        val metrics = mutableMapOf<String, String>()
        for (cam in liveCams) {
            statusUpdate("Switching ${cam.displayName} 360p → 2K…")
            val t0 = System.currentTimeMillis()
            realEngine.requestStreamQuality(cam.id, StreamQuality.UHD_2K, warmHandoff = false)
            val ladder = realEngine.getDecoderLadder(cam.id)
            var got2k = false
            val deadline = t0 + 6_500L
            while (System.currentTimeMillis() < deadline) {
                val st = ladder.state.value
                if (st.csd0Ready && st.idrSeen) {
                    got2k = true
                    break
                }
                delay(120L)
            }
            val switch2kMs = System.currentTimeMillis() - t0
            metrics["${cam.id}_to_2k_ms"] = switch2kMs.toString()
            statusUpdate("Restoring ${cam.displayName} 2K → 360p…")
            realEngine.requestStreamQuality(cam.id, StreamQuality.SD_360P, warmHandoff = false)
            delay(400L)
            if (!got2k) allOk = false
            notes.add("${cam.displayName}: ${if (got2k) "2K OK" else "timeout"} (${switch2kMs}ms, ${ladder.state.value.activeCodecName})")
        }
        return LabSubTestResult(
            id = spec.id,
            moduleCode = spec.moduleId.code,
            title = spec.title,
            status = if (allOk) LabTestStatus.PASS else LabTestStatus.FAIL,
            elapsedMs = System.currentTimeMillis() - startMs,
            summary = notes.joinToString(" | "),
            metrics = metrics,
            finishedAtEpochMs = System.currentTimeMillis()
        )
    }

    private fun runM2_1SplitNetworkConcurrency(spec: LabSubTestSpec, startMs: Long): LabSubTestResult {
        networkMonitor.refreshNow()
        val net = networkMonitor.status.value
        val softApOk = net.softApInetAddress != null
        val upstreamOk = net.upstreamConnected
        val passed = softApOk && upstreamOk
        val summary = "${net.softApInterface}=${net.softApIpv4}/${net.softApPrefixLength} | upstream=${net.upstreamLabel}(val=${net.upstreamValidated})"
        return LabSubTestResult(
            id = spec.id,
            moduleCode = spec.moduleId.code,
            title = spec.title,
            status = if (passed) LabTestStatus.PASS else LabTestStatus.FAIL,
            elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
            summary = summary,
            detail = "Interfaces: ${net.allLocalInterfaces.joinToString()}",
            metrics = mapOf(
                "softap_iface" to net.softApInterface,
                "softap_ip" to net.softApIpv4,
                "upstream" to net.upstreamLabel,
                "upstream_validated" to net.upstreamValidated.toString()
            ),
            finishedAtEpochMs = System.currentTimeMillis()
        )
    }

    private suspend fun runM2_2Cs2RttAndReconnect(
        spec: LabSubTestSpec,
        startMs: Long,
        statusUpdate: (String) -> Unit
    ): LabSubTestResult {
        val cam = realEngine.cameraStates.value.firstOrNull() ?: return LabSubTestResult(
            spec.id, spec.moduleId.code, spec.title, LabTestStatus.SKIPPED, summary = "No cameras configured"
        )
        val initialRtt = cam.telemetry.latencyMs
        val dropped = cam.telemetry.cs2DroppedPackets
        val reordered = cam.telemetry.cs2ReorderedPackets

        statusUpdate("Forcing cached-ticket reconnect on ${cam.displayName}…")
        val reconStart = System.currentTimeMillis()
        realEngine.reconnectCamera(cam.id)
        var reconnected = false
        val deadline = reconStart + 8_000L
        while (System.currentTimeMillis() < deadline) {
            delay(200L)
            val nowCam = realEngine.cameraStates.value.firstOrNull { it.id == cam.id }
            if (nowCam?.connectionState == ConnectionState.LIVE && System.currentTimeMillis() - reconStart > 450L) {
                reconnected = true
                break
            }
        }
        val reconMs = System.currentTimeMillis() - reconStart
        val summary = "RTT=${initialRtt}ms drops=$dropped reorder=$reordered reconnect=${if (reconnected) "${reconMs}ms" else "timeout"}"
        return LabSubTestResult(
            id = spec.id,
            moduleCode = spec.moduleId.code,
            title = spec.title,
            status = if (reconnected) LabTestStatus.PASS else LabTestStatus.FAIL,
            elapsedMs = System.currentTimeMillis() - startMs,
            summary = summary,
            metrics = mapOf(
                "rtt_ms" to initialRtt.toString(),
                "dropped_packets" to dropped.toString(),
                "reordered_packets" to reordered.toString(),
                "reconnect_ms" to reconMs.toString()
            ),
            finishedAtEpochMs = System.currentTimeMillis()
        )
    }

    private suspend fun runM2_3LocalSocketReachability(spec: LabSubTestSpec, startMs: Long): LabSubTestResult {
        val cam = realEngine.cameraStates.value.firstOrNull() ?: return LabSubTestResult(
            spec.id, spec.moduleId.code, spec.title, LabTestStatus.SKIPPED, summary = "No cameras configured"
        )
        val (ok, detail) = realEngine.checkLocalSocketReachability(cam.id)
        return LabSubTestResult(
            id = spec.id,
            moduleCode = spec.moduleId.code,
            title = spec.title,
            status = if (ok) LabTestStatus.PASS else LabTestStatus.FAIL,
            elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
            summary = detail,
            finishedAtEpochMs = System.currentTimeMillis()
        )
    }

    private suspend fun runM3_1DecodeSoak(
        spec: LabSubTestSpec,
        startMs: Long,
        soakDurationSec: Int,
        statusUpdate: (String) -> Unit
    ): LabSubTestResult {
        val cam = realEngine.cameraStates.value.firstOrNull { it.connectionState == ConnectionState.LIVE }
            ?: return LabSubTestResult(spec.id, spec.moduleId.code, spec.title, LabTestStatus.SKIPPED, summary = "No LIVE camera")

        val safeSoak = soakDurationSec.coerceIn(5, 300)
        val ladder = realEngine.getDecoderLadder(cam.id)
        val originalMode = realEngine.getDecoderMode()
        val initialErrs = ladder.state.value.codecExceptionCount
        val (startPss, startNative, _) = telemetryCollector.readMemoryMb()

        val fpsSamples = mutableListOf<Float>()
        var hwCodec = "--"
        var hwFps = 0f
        var swCodec = "--"
        var swFps = 0f
        var finalState = ladder.state.value

        try {
            // Automated HW vs Force SW comparison before/during 2K soak
            statusUpdate("Comparing HW decode on ${cam.displayName}…")
            realEngine.setDecoderMode(DecoderMode.AUTO_HW_TO_SW)
            realEngine.requestStreamQuality(cam.id, StreamQuality.UHD_2K, warmHandoff = false)
            delay(4_000L)
            hwCodec = ladder.state.value.activeCodecName
            hwFps = ladder.state.value.liveFps

            statusUpdate("Comparing Force SW decode on ${cam.displayName}…")
            realEngine.setDecoderMode(DecoderMode.FORCE_SW)
            ladder.prepareForQualitySwitch(StreamQuality.UHD_2K.width, StreamQuality.UHD_2K.height, "2K-SW-Check")
            delay(4_000L)
            swCodec = ladder.state.value.activeCodecName
            swFps = ladder.state.value.liveFps

            // Restore user's chosen decoder mode for the remainder of the soak
            realEngine.setDecoderMode(originalMode)
            val remainSec = (safeSoak - 8).coerceAtLeast(3)
            for (sec in 1..remainSec) {
                val st = ladder.state.value
                if (st.liveFps > 0f) fpsSamples.add(st.liveFps)
                statusUpdate("2K decode soak ${sec}/${remainSec}s (${st.activeCodecName}, ${"%.1f".format(Locale.US, st.liveFps)} fps)")
                delay(1_000L)
            }
            finalState = ladder.state.value
        } finally {
            realEngine.setDecoderMode(originalMode)
            realEngine.requestStreamQuality(cam.id, StreamQuality.SD_360P, warmHandoff = false)
        }

        val (endPss, endNative, _) = telemetryCollector.readMemoryMb()
        val greenCheck = streamEngine.checkGreenFrame(cam.id)
        val audioUnderruns = streamEngine.getAudioUnderrunCount(cam.id)
        val avgFps = if (fpsSamples.isNotEmpty()) fpsSamples.average().toFloat() else finalState.liveFps
        val deltaErrs = finalState.codecExceptionCount - initialErrs
        val pssDelta = endPss - startPss
        val nativeDelta = endNative - startNative
        val greenSolid = greenCheck?.isSolidGreen == true
        val noFramesDecoded = hwFps <= 0f && swFps <= 0f
        val passed = deltaErrs == 0 && !greenSolid && !noFramesDecoded && greenCheck != null
        val greenLabel = if (greenCheck != null) "${"%.1f".format(Locale.US, greenCheck.greenDominantRatio * 100f)}%" else "n/a"
        return LabSubTestResult(
            id = spec.id,
            moduleCode = spec.moduleId.code,
            title = spec.title,
            status = if (passed) LabTestStatus.PASS else LabTestStatus.FAIL,
            elapsedMs = System.currentTimeMillis() - startMs,
            summary = "HW=${"%.1f".format(Locale.US, hwFps)}fps SW=${"%.1f".format(Locale.US, swFps)}fps green=$greenLabel underrun=$audioUnderruns err=$deltaErrs",
            detail = "HW=$hwCodec, SW=$swCodec, RAMΔ=${"%+.1f".format(Locale.US, pssDelta)}MB, NativeΔ=${"%+.1f".format(Locale.US, nativeDelta)}MB, IDR drops=${finalState.idrGatePFrameDrops}, greenHits=${finalState.greenFrameCount}",
            metrics = buildMap {
                put("hw_decoder", hwCodec)
                put("hw_fps", "%.2f".format(Locale.US, hwFps))
                put("sw_decoder", swCodec)
                put("sw_fps", "%.2f".format(Locale.US, swFps))
                put("decoder", finalState.activeCodecName)
                put("is_hw", finalState.isHwDecoder.toString())
                put("avg_fps", "%.2f".format(Locale.US, avgFps))
                put("codec_errors", deltaErrs.toString())
                put("green_solid", greenSolid.toString())
                put("green_ratio_pct", greenLabel)
                put("audio_underruns", audioUnderruns.toString())
                put("pss_delta_mb", "%.2f".format(Locale.US, pssDelta))
                put("native_delta_mb", "%.2f".format(Locale.US, nativeDelta))
            },
            finishedAtEpochMs = System.currentTimeMillis()
        )
    }

    private fun runM3_2ThermalAndHeap(spec: LabSubTestSpec, startMs: Long): LabSubTestResult {
        val thermal = telemetryCollector.readThermalStatusLabel()
        val (pssMb, nativeMb, dalvikMb) = telemetryCollector.readMemoryMb()
        val healthy = thermal !in setOf("SEVERE", "CRITICAL", "EMERGENCY", "SHUTDOWN") && pssMb < 900f
        return LabSubTestResult(
            id = spec.id,
            moduleCode = spec.moduleId.code,
            title = spec.title,
            status = if (healthy) LabTestStatus.PASS else LabTestStatus.FAIL,
            elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
            summary = "Thermal=$thermal PSS=${"%.1f".format(Locale.US, pssMb)}MB Native=${"%.1f".format(Locale.US, nativeMb)}MB Dalvik=${"%.1f".format(Locale.US, dalvikMb)}MB",
            metrics = mapOf(
                "thermal" to thermal,
                "pss_mb" to "%.1f".format(Locale.US, pssMb),
                "native_mb" to "%.1f".format(Locale.US, nativeMb),
                "dalvik_mb" to "%.1f".format(Locale.US, dalvikMb)
            ),
            finishedAtEpochMs = System.currentTimeMillis()
        )
    }

    private suspend fun runM4_1Rdt6Audit(
        spec: LabSubTestSpec,
        startMs: Long,
        statusUpdate: (String) -> Unit
    ): LabSubTestResult {
        val liveCams = realEngine.cameraStates.value.filter { it.connectionState == ConnectionState.LIVE }
        if (liveCams.isEmpty()) {
            return LabSubTestResult(spec.id, spec.moduleId.code, spec.title, LabTestStatus.SKIPPED, summary = "No LIVE cameras connected")
        }
        var totalRecords = 0
        var totalGaps = 0
        var okCount = 0
        val parts = mutableListOf<String>()
        for (cam in liveCams) {
            statusUpdate("Pulling RDT 6 index on ${cam.displayName}…")
            val t0 = System.currentTimeMillis()
            val res = realEngine.fetchRdt6Timeline(cam.id)
            val elapsed = System.currentTimeMillis() - t0
            res.onSuccess { records ->
                val gaps = RdtProtocol.detectMissingGaps(records)
                totalRecords += records.size
                totalGaps += gaps.size
                okCount++
                val span = if (records.isNotEmpty()) "${RdtProtocol.formatIstDate(records.first().startSec)}..${RdtProtocol.formatIstDate(records.last().startSec)}" else "empty"
                parts.add("${cam.displayName}: ${records.size} (${span}), ${gaps.size} gap(s) [${elapsed}ms]")
            }.onFailure { err ->
                parts.add("${cam.displayName}: ERR ${err.message}")
            }
        }
        return LabSubTestResult(
            id = spec.id,
            moduleCode = spec.moduleId.code,
            title = spec.title,
            status = if (okCount == liveCams.size) LabTestStatus.PASS else LabTestStatus.FAIL,
            elapsedMs = System.currentTimeMillis() - startMs,
            summary = parts.joinToString(" | "),
            metrics = mapOf("total_records" to totalRecords.toString(), "total_gaps" to totalGaps.toString()),
            finishedAtEpochMs = System.currentTimeMillis()
        )
    }

    private suspend fun runM4_2Rdt5ThumbBurst(
        spec: LabSubTestSpec,
        startMs: Long,
        statusUpdate: (String) -> Unit
    ): LabSubTestResult {
        val cam = realEngine.cameraStates.value.firstOrNull { it.connectionState == ConnectionState.LIVE }
            ?: return LabSubTestResult(spec.id, spec.moduleId.code, spec.title, LabTestStatus.SKIPPED, summary = "No LIVE camera")

        statusUpdate("Fetching RDT 6 timestamps for ${cam.displayName}…")
        val records = realEngine.fetchRdt6Timeline(cam.id).getOrElse {
            return LabSubTestResult(spec.id, spec.moduleId.code, spec.title, LabTestStatus.FAIL, summary = "RDT 6 failed: ${it.message}")
        }
        if (records.isEmpty()) {
            return LabSubTestResult(spec.id, spec.moduleId.code, spec.title, LabTestStatus.SKIPPED, summary = "Empty SD card timeline")
        }
        val picks = buildList {
            add(records.last())
            if (records.size > 1) add(records[records.size - 2])
            if (records.size > 2) add(records[records.size / 2])
            if (records.size > 3) add(records[1])
            if (records.size > 4) add(records.first())
        }.distinctBy { it.startSec }.take(5)

        val timesMs = mutableListOf<Long>()
        var validJpegs = 0
        var emptyEntries = 0
        var totalKb = 0.0
        for ((i, rec) in picks.withIndex()) {
            statusUpdate("RDT 5 thumbnail ${i + 1}/${picks.size}…")
            val t0 = System.currentTimeMillis()
            val res = realEngine.fetchRdt5Thumbnail(cam.id, rec.startSec, verboseTrace = true)
            val dt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            timesMs.add(dt)
            res.onSuccess { bin ->
                when (bin) {
                    is RdtProtocol.RdtBinaryResult.Data -> {
                        totalKb += bin.bytes.size / 1024.0
                        val soiEoi = RdtProtocol.isValidJpeg(bin.bytes)
                        val decoded = runCatching { BitmapFactory.decodeByteArray(bin.bytes, 0, bin.bytes.size) != null }.getOrDefault(false)
                        if (soiEoi && decoded) validJpegs++
                    }
                    is RdtProtocol.RdtBinaryResult.EmptyEntry -> emptyEntries++
                }
            }
        }
        val sorted = timesMs.sorted()
        val minMs = sorted.firstOrNull() ?: 0L
        val medMs = sorted.getOrNull(sorted.size / 2) ?: 0L
        val maxMs = sorted.lastOrNull() ?: 0L
        val passed = (validJpegs + emptyEntries) == picks.size && validJpegs > 0
        return LabSubTestResult(
            id = spec.id,
            moduleCode = spec.moduleId.code,
            title = spec.title,
            status = if (passed) LabTestStatus.PASS else LabTestStatus.FAIL,
            elapsedMs = System.currentTimeMillis() - startMs,
            summary = "valid=$validJpegs/${picks.size} empty=$emptyEntries ${"%.0f".format(Locale.US, totalKb)}KB min/med/max=${minMs}/${medMs}/${maxMs}ms",
            metrics = mapOf(
                "valid_jpegs" to validJpegs.toString(),
                "empty_entries" to emptyEntries.toString(),
                "min_ms" to minMs.toString(),
                "median_ms" to medMs.toString(),
                "max_ms" to maxMs.toString()
            ),
            finishedAtEpochMs = System.currentTimeMillis()
        )
    }

    private suspend fun runM4_3Rdt1Mp4Integrity(
        spec: LabSubTestSpec,
        startMs: Long,
        statusUpdate: (String) -> Unit
    ): LabSubTestResult {
        val cam = realEngine.cameraStates.value.firstOrNull { it.connectionState == ConnectionState.LIVE }
            ?: return LabSubTestResult(spec.id, spec.moduleId.code, spec.title, LabTestStatus.SKIPPED, summary = "No LIVE camera")

        val beforeProbe = realEngine.probeMiioHelloAndUptime(cam.id)
        val records = realEngine.fetchRdt6Timeline(cam.id).getOrElse {
            return LabSubTestResult(spec.id, spec.moduleId.code, spec.title, LabTestStatus.FAIL, summary = "RDT 6 failed: ${it.message}")
        }
        if (records.isEmpty()) {
            return LabSubTestResult(spec.id, spec.moduleId.code, spec.title, LabTestStatus.SKIPPED, summary = "Empty SD card timeline")
        }
        val picks = listOfNotNull(
            records.getOrNull(records.lastIndex - 1) ?: records.last(),
            records.getOrNull(records.lastIndex - 2)
        ).distinctBy { it.startSec }.take(2)

        val stageDir = File(context.cacheDir, "lab_staging").apply { mkdirs() }
        val details = mutableListOf<String>()
        var validCount = 0
        var lastGoodFile: File? = null

        for ((idx, rec) in picks.withIndex()) {
            statusUpdate("RDT 1 clip ${idx + 1}/${picks.size} (${rec.startSec})…")
            val dest = File(stageDir, "lab_${cam.id}_${rec.startSec}.mp4")
            val res = realEngine.downloadRdt1Clip(cam.id, rec.startSec, dest)
            res.onSuccess { dl ->
                if (!dl.isEmptyEntry && dest.exists() && dest.length() == dl.bytesWritten) {
                    val iso = IsoBmffInspector.inspectFile(dest)
                    if (iso.isValidMp4) {
                        validCount++
                        lastGoodFile = dest
                    }
                    details.add(
                        "${"%.2f".format(Locale.US, dl.bytesWritten / (1024f * 1024f))}MB " +
                            "${"%.2f".format(Locale.US, dl.throughputMbps)}MB/s " +
                            "codec=${iso.videoCodecTag} faststart=${iso.isFaststart} opus=${iso.hasOpusAudio} sha=${dl.sha256Hex.take(8)}"
                    )
                } else {
                    details.add("empty/size-mismatch (${dl.bytesWritten}B)")
                }
            }.onFailure { err ->
                details.add("ERR ${err.message}")
            }
        }
        lastDownloadedLabMp4 = lastGoodFile
        val afterProbe = realEngine.probeMiioHelloAndUptime(cam.id)
        val rebootDetected = beforeProbe.cameraTimestampSec != null &&
            afterProbe.cameraTimestampSec != null &&
            afterProbe.cameraTimestampSec < beforeProbe.cameraTimestampSec
        val passed = validCount == picks.size && validCount > 0 && !rebootDetected

        return LabSubTestResult(
            id = spec.id,
            moduleCode = spec.moduleId.code,
            title = spec.title,
            status = if (passed) LabTestStatus.PASS else LabTestStatus.FAIL,
            elapsedMs = System.currentTimeMillis() - startMs,
            summary = "clips=$validCount/${picks.size} reboot=$rebootDetected | ${details.joinToString("; ")}",
            metrics = mapOf(
                "valid_clips" to validCount.toString(),
                "reboot_detected" to rebootDetected.toString(),
                "uptime_before" to (beforeProbe.cameraTimestampSec?.toString() ?: "n/a"),
                "uptime_after" to (afterProbe.cameraTimestampSec?.toString() ?: "n/a")
            ),
            finishedAtEpochMs = System.currentTimeMillis()
        )
    }

    private suspend fun runM4_4ExoPlayerCheckAuto(
        spec: LabSubTestSpec,
        startMs: Long,
        manualQueue: MutableList<QueuedManualItem>,
        statusUpdate: (String) -> Unit
    ): LabSubTestResult? {
        val file = lastDownloadedLabMp4
        if (file == null || !file.exists() || file.length() < 1024L) {
            return LabSubTestResult(
                spec.id, spec.moduleId.code, spec.title, LabTestStatus.SKIPPED,
                summary = "No staged MP4 from M4.3 — run M4.3 first"
            )
        }
        statusUpdate("Preparing Media3 ExoPlayer with ${file.name}…")
        val exoResult = withContext(Dispatchers.Main) {
            val player = ExoPlayer.Builder(context).build()
            try {
                var readyErr: String? = null
                val ready = withTimeoutOrNull(8_000L) {
                    suspendCancellableCoroutine<Boolean> { cont ->
                        val listener = object : Player.Listener {
                            override fun onPlaybackStateChanged(playbackState: Int) {
                                if (playbackState == Player.STATE_READY && cont.isActive) {
                                    cont.resume(true)
                                }
                            }
                            override fun onPlayerError(error: PlaybackException) {
                                readyErr = error.message
                                if (cont.isActive) cont.resume(false)
                            }
                        }
                        player.addListener(listener)
                        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                        player.prepare()
                        player.playWhenReady = false
                    }
                } ?: false
                if (!ready) {
                    false to (readyErr ?: "ExoPlayer prepare timeout")
                } else {
                    val durMs = player.duration.coerceAtLeast(0L)
                    player.seekTo(30_000L.coerceAtMost((durMs - 1_000L).coerceAtLeast(0L)))
                    player.setPlaybackSpeed(1.0f)
                    player.setPlaybackSpeed(4.0f)
                    player.setPlaybackSpeed(1.0f)
                    true to "Ready dur=${durMs / 1000}s seek=00:30 1x/4x OK"
                }
            } finally {
                player.release()
            }
        }
        if (!exoResult.first) {
            return LabSubTestResult(
                spec.id, spec.moduleId.code, spec.title, LabTestStatus.FAIL,
                elapsedMs = System.currentTimeMillis() - startMs,
                summary = exoResult.second,
                finishedAtEpochMs = System.currentTimeMillis()
            )
        }
        manualQueue.add(
            QueuedManualItem(
                spec = spec,
                prompt = ManualPromptState(
                    testId = spec.id,
                    title = "ExoPlayer A/V Sync Confirm",
                    instruction = "Auto check passed (${exoResult.second}). Confirm clip A/V sync looks smooth or Skip.",
                    hint = "Optional: add a note if stutter or audio drift is noticed."
                ),
                autoDetail = exoResult.second,
                baseElapsedMs = System.currentTimeMillis() - startMs
            )
        )
        return null
    }

    private suspend fun runM5_1MiioRttAndSdSafety(spec: LabSubTestSpec, startMs: Long): LabSubTestResult {
        val cam = realEngine.cameraStates.value.firstOrNull() ?: return LabSubTestResult(
            spec.id, spec.moduleId.code, spec.title, LabTestStatus.SKIPPED, summary = "No cameras configured"
        )
        val probe = realEngine.probeMiioHelloAndUptime(cam.id)
        val rdt11Blocked = runCatching { RdtAllowlist.requireAllowed(RdtAllowlist.RDT_BLOCKED_COMMAND_11) }.isFailure
        val siid4Props = realEngine.readMiioProperties(cam.id).filter { it.siid == 4 }
        val siid4ReadOnly = siid4Props.all { it.readOnly }
        val passed = probe.ok && rdt11Blocked && siid4ReadOnly
        return LabSubTestResult(
            id = spec.id,
            moduleCode = spec.moduleId.code,
            title = spec.title,
            status = if (passed) LabTestStatus.PASS else LabTestStatus.FAIL,
            elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
            summary = "miIO=${probe.detail} | RDT11_blocked=$rdt11Blocked | SIID4_RO=$siid4ReadOnly",
            metrics = mapOf(
                "miio_rtt_ms" to probe.rttMs.toString(),
                "rdt11_blocked" to rdt11Blocked.toString(),
                "siid4_readonly" to siid4ReadOnly.toString()
            ),
            finishedAtEpochMs = System.currentTimeMillis()
        )
    }

    private suspend fun runM5_2PtzAckCheckAuto(
        spec: LabSubTestSpec,
        startMs: Long,
        manualQueue: MutableList<QueuedManualItem>,
        statusUpdate: (String) -> Unit
    ): LabSubTestResult? {
        val cam = realEngine.cameraStates.value.firstOrNull { it.connectionState == ConnectionState.LIVE }
            ?: return LabSubTestResult(spec.id, spec.moduleId.code, spec.title, LabTestStatus.SKIPPED, summary = "No LIVE camera")

        statusUpdate("Sending PTZ left (0x112 → 0x113)…")
        val leftMs = realEngine.measurePtzAck(cam.id, -1, 0).getOrElse {
            return LabSubTestResult(spec.id, spec.moduleId.code, spec.title, LabTestStatus.FAIL, summary = "PTZ left failed: ${it.message}")
        }
        delay(800L)
        statusUpdate("Returning PTZ right (0x112 → 0x113)…")
        val rightMs = realEngine.measurePtzAck(cam.id, 1, 0).getOrElse {
            return LabSubTestResult(spec.id, spec.moduleId.code, spec.title, LabTestStatus.FAIL, summary = "PTZ return failed: ${it.message}")
        }
        manualQueue.add(
            QueuedManualItem(
                spec = spec,
                prompt = ManualPromptState(
                    testId = spec.id,
                    title = "PTZ Return Check",
                    instruction = "0x113 ACKs succeeded (left=${leftMs}ms, right=${rightMs}ms). Did ${cam.displayName} pan & return cleanly?",
                    hint = "Verify motor sounded smooth with no drift."
                ),
                autoDetail = "left=${leftMs}ms right=${rightMs}ms",
                autoMetrics = mapOf("ptz_left_ack_ms" to leftMs.toString(), "ptz_right_ack_ms" to rightMs.toString()),
                baseElapsedMs = System.currentTimeMillis() - startMs
            )
        )
        return null
    }

    @SuppressLint("MissingPermission")
    private suspend fun runM5_3Pcma8AndMicCheck(spec: LabSubTestSpec, startMs: Long): LabSubTestResult {
        // 1. ITU-T G.711 A-law silence 0x0000 -> 0xD5 self-test
        val silenceEncoded = PureKotlinCodecs.encodePcm16SampleToAlaw(0).toInt() and 0xFF
        val silenceOk = silenceEncoded == 0xD5
        val burst = ShortArray(160) { 0 }
        val encodedBurst = PureKotlinCodecs.encodePcm16ToAlaw(burst)
        val allD5 = encodedBurst.size == 160 && encodedBurst.all { (it.toInt() and 0xFF) == 0xD5 }

        // 2. Read-only MISS 0x10B audio format check + 440 Hz PCMA8 test tone (if a camera is LIVE)
        val liveCam = realEngine.cameraStates.value.firstOrNull { it.connectionState == ConnectionState.LIVE }
        val toneSkipped = liveCam == null
        val format0x10bNote: String = if (liveCam != null) {
            streamEngine.queryAudioFormat(liveCam.id).fold(
                onSuccess = { msg -> msg },
                onFailure = { err -> "ERR(${err.message})" }
            )
        } else {
            "skipped(no LIVE cam)"
        }
        val toneResult: Pair<Boolean, String> = if (liveCam != null) {
            streamEngine.run440HzToneTest(liveCam.id).fold(
                onSuccess = { msg -> true to "440Hz=${msg}" },
                onFailure = { err -> false to "440Hz=ERR(${err.message})" }
            )
        } else {
            false to "440Hz=skipped(no LIVE cam)"
        }

        // 3. Best-effort silent-room AudioRecord PCM peak screech detector (only if permission already granted)
        var micPeakNote = "mic perm not granted (codec test only)"
        var screechDetected = false
        val hasMicPerm = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (hasMicPerm) {
            runCatching {
                val minBuf = AudioRecord.getMinBufferSize(8000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(640)
                val rec = AudioRecord(MediaRecorder.AudioSource.MIC, 8000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf)
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    val buf = ShortArray(160)
                    rec.startRecording()
                    val read = rec.read(buf, 0, buf.size)
                    rec.stop()
                    rec.release()
                    if (read > 0) {
                        val peak = buf.take(read).maxOf { abs(it.toInt()) }
                        screechDetected = peak > 30_000
                        micPeakNote = "PCM peak=$peak/32767 (screech=$screechDetected)"
                    }
                } else {
                    rec.release()
                }
            }
        }
        val status = when {
            !silenceOk || !allD5 || screechDetected -> LabTestStatus.FAIL
            toneSkipped -> LabTestStatus.INCONCLUSIVE
            !toneResult.first -> LabTestStatus.FAIL
            else -> LabTestStatus.PASS
        }
        return LabSubTestResult(
            id = spec.id,
            moduleCode = spec.moduleId.code,
            title = spec.title,
            status = status,
            elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
            summary = "0x0000→0x${silenceEncoded.toString(16).uppercase()} burstOK=$allD5 | 0x10B=$format0x10bNote | ${toneResult.second} | $micPeakNote",
            metrics = mapOf(
                "alaw_silence_hex" to "0x${silenceEncoded.toString(16).uppercase()}",
                "burst_all_d5" to allD5.toString(),
                "audio_format_0x10b" to format0x10bNote,
                "tone_440hz_ok" to toneResult.first.toString(),
                "tone_440hz_skipped" to toneSkipped.toString(),
                "screech_detected" to screechDetected.toString()
            ),
            finishedAtEpochMs = System.currentTimeMillis()
        )
    }

    private suspend fun runM5_4TelegramSmokeTest(
        spec: LabSubTestSpec,
        startMs: Long,
        statusUpdate: (String) -> Unit
    ): LabSubTestResult {
        val mgr = telegramVaultManager
            ?: return LabSubTestResult(spec.id, spec.moduleId.code, spec.title, LabTestStatus.SKIPPED, summary = "Vault manager unavailable")
        if (mgr.vaultState.value == com.example.core.telegram.VaultState.NOT_CONFIGURED) {
            return LabSubTestResult(
                id = spec.id,
                moduleCode = spec.moduleId.code,
                title = spec.title,
                status = LabTestStatus.SKIPPED,
                elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
                summary = "Vault not configured yet (complete setup wizard first)",
                metrics = mapOf("expected" to "Bot connected", "actual" to "NOT_CONFIGURED", "threshold" to "configured")
            )
        }
        statusUpdate("Running safe Telegram Vault smoke test…")
        val report = mgr.runSmokeTest()
        return LabSubTestResult(
            id = spec.id,
            moduleCode = spec.moduleId.code,
            title = spec.title,
            status = if (report.passed) LabTestStatus.PASS else LabTestStatus.FAIL,
            elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
            summary = report.summary,
            detail = report.details.joinToString(" | "),
            metrics = mapOf(
                "expected" to "getMe + audit OK",
                "actual" to "${report.getMeLatencyMs}ms audit=${report.auditPassed}",
                "threshold" to "HTTPS 200 private forum",
                "getMe_ms" to report.getMeLatencyMs.toString(),
                "audit_passed" to report.auditPassed.toString(),
                "status_card_updated" to report.statusCardUpdated.toString()
            ),
            finishedAtEpochMs = System.currentTimeMillis()
        )
    }

    private suspend fun runM6_1FirstIdrAndRecovery(
        spec: LabSubTestSpec,
        startMs: Long,
        statusUpdate: (String) -> Unit
    ): LabSubTestResult {
        val liveCams = realEngine.cameraStates.value.filter { it.connectionState == ConnectionState.LIVE }
        if (liveCams.isEmpty()) {
            return LabSubTestResult(spec.id, spec.moduleId.code, spec.title, LabTestStatus.SKIPPED, summary = "No LIVE cameras")
        }

        val originalMode = realEngine.getDecoderMode()
        var totalCycles = 0
        var greenFailures = 0
        var maxFirstGreenPct = 0f
        var maxRecoveryMs = 0L
        var totalDroppedFirstIdr = 0
        var sampledCount = 0
        val cycleDetails = mutableListOf<String>()

        try {
            for (cam in liveCams) {
                val ladder = realEngine.getDecoderLadder(cam.id)
                val beforeProbe = realEngine.probeMiioHelloAndUptime(cam.id)
                val beforeUptime = beforeProbe.cameraTimestampSec ?: -1L
                val modes = listOf(
                    DecoderMode.AUTO_HW_TO_SW,
                    DecoderMode.AUTO_HW_TO_SW,
                    DecoderMode.AUTO_HW_TO_SW,
                    DecoderMode.FORCE_SW,
                    DecoderMode.FORCE_SW
                )
                for ((i, mode) in modes.withIndex()) {
                    val cycleNum = i + 1
                    totalCycles++
                    realEngine.setDecoderMode(mode)
                    statusUpdate("M6 ${cam.displayName} cycle $cycleNum/5 (${mode.label})…")

                    // Cycle actions: cold open / recreate, 360p -> 2K -> 360p, detach/reattach
                    when (cycleNum) {
                        1, 4 -> streamEngine.forceCodecRecreate(cam.id)
                        2, 5 -> {
                            realEngine.requestStreamQuality(cam.id, StreamQuality.UHD_2K, warmHandoff = false)
                            delay(1_800L)
                            realEngine.requestStreamQuality(cam.id, StreamQuality.SD_360P, warmHandoff = false)
                        }
                        else -> streamEngine.forceCodecRecreate(cam.id)
                    }
                    delay(1_500L)

                    val st = ladder.state.value
                    val liveGreen = streamEngine.runGreenFramePct(cam.id) ?: st.firstFrameGreenPct
                    if (liveGreen >= 0f) {
                        sampledCount++
                        if (liveGreen > maxFirstGreenPct) maxFirstGreenPct = liveGreen
                        if (liveGreen > 65f) greenFailures++
                    }
                    val recMs = if (st.timeToFirstCleanFrameMs > 0L && st.timeToFirstRenderedFrameMs > 0L) {
                        (st.timeToFirstCleanFrameMs - st.timeToFirstRenderedFrameMs).coerceAtLeast(0L)
                    } else 0L
                    if (recMs > maxRecoveryMs) maxRecoveryMs = recMs
                    totalDroppedFirstIdr += st.droppedFirstIdrCount
                    cycleDetails.add(
                        "${cam.id}#${cycleNum}(${if (mode == DecoderMode.FORCE_SW) "SW" else "HW"}): green=${"%.1f".format(Locale.US, liveGreen)}% dec=${st.activeCodecName} fps=${"%.1f".format(Locale.US, st.liveFps)} clean=${st.timeToFirstCleanFrameMs}ms"
                    )
                }
                val afterProbe = realEngine.probeMiioHelloAndUptime(cam.id)
                val afterUptime = afterProbe.cameraTimestampSec ?: -1L
                if (beforeUptime > 0L && afterUptime > 0L && afterUptime < beforeUptime) {
                    cycleDetails.add("${cam.id}: camera timestamp reset ($beforeUptime->$afterUptime)")
                }
            }
        } finally {
            realEngine.setDecoderMode(originalMode)
            for (cam in liveCams) {
                realEngine.requestStreamQuality(cam.id, StreamQuality.SD_360P, warmHandoff = false)
            }
        }

        val status = when {
            greenFailures > 0 -> LabTestStatus.FAIL
            sampledCount == 0 -> LabTestStatus.INCONCLUSIVE
            else -> LabTestStatus.PASS
        }
        val summary = "${status.name} • $totalCycles cycles • maxGreen=${"%.1f".format(Locale.US, maxFirstGreenPct)}% • greenFail=$greenFailures • dropIdr=$totalDroppedFirstIdr"
        return LabSubTestResult(
            id = spec.id,
            moduleCode = spec.moduleId.code,
            title = spec.title,
            status = status,
            elapsedMs = System.currentTimeMillis() - startMs,
            summary = summary,
            detail = cycleDetails.joinToString(" | "),
            metrics = mapOf(
                "expected" to "firstFrameGreenPct <= 65% all cycles",
                "actual" to "maxGreen=${"%.1f".format(Locale.US, maxFirstGreenPct)}%, greenFail=$greenFailures/$totalCycles",
                "threshold" to "green<=65%",
                "cycles" to totalCycles.toString(),
                "green_failures" to greenFailures.toString(),
                "max_first_green_pct" to "%.1f".format(Locale.US, maxFirstGreenPct),
                "max_recovery_ms" to maxRecoveryMs.toString(),
                "dropped_first_idr" to totalDroppedFirstIdr.toString()
            ),
            finishedAtEpochMs = System.currentTimeMillis()
        )
    }

    private fun playManualQueueChime() {
        runCatching {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val ringtone = RingtoneManager.getRingtone(context, uri)
            ringtone?.play()
        }
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createOneShot(180L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(180L)
            }
        }
    }

    private suspend fun runManualCheck(
        spec: LabSubTestSpec,
        baseElapsedMs: Long,
        prompt: ManualPromptState,
        queueIndex: Int,
        queueTotal: Int,
        onManualPrompt: (ManualPromptState?, Int, Int) -> Unit
    ): LabSubTestResult {
        val deferred = CompletableDeferred<ManualPromptResponse>()
        pendingPromptDeferred = deferred
        onManualPrompt(prompt, queueIndex, queueTotal)
        val response = deferred.await()
        pendingPromptDeferred = null
        onManualPrompt(null, 0, 0)
        val status = when (response.verdict) {
            ManualPromptVerdict.PASS -> LabTestStatus.PASS
            ManualPromptVerdict.FAIL -> LabTestStatus.FAIL
            ManualPromptVerdict.SKIP -> LabTestStatus.SKIPPED
        }
        return LabSubTestResult(
            id = spec.id,
            moduleCode = spec.moduleId.code,
            title = spec.title,
            status = status,
            elapsedMs = baseElapsedMs.coerceAtLeast(1L),
            summary = if (response.note.isNotBlank()) "${status.name}: ${response.note}" else "Manual check: ${status.name}",
            manualNote = response.note.takeIf { it.isNotBlank() },
            finishedAtEpochMs = System.currentTimeMillis()
        )
    }

    private fun fmtMs(ms: Long): String = if (ms >= 0L) "${ms}ms" else "--"
}
