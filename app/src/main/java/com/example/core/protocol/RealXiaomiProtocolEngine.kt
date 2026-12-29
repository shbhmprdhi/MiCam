package com.example.core.protocol

import android.util.Base64
import com.example.core.data.StartupPerfTracker
import com.example.core.data.datastore.DecoderMode
import com.example.core.data.datastore.FastBootCamera
import com.example.core.media.HevcDecoderLadder
import com.example.core.media.LiveOpusAudioPlayer
import com.example.core.network.NetworkMonitor
import com.example.core.stream.AlarmAndToneSynthesizer
import com.example.core.stream.AlarmPreset
import com.example.core.stream.AudioFramePacer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure Kotlin real protocol engine for India-market Xiaomi MJSXJ18CM
 * (chuangmi.camera.029b06, FW 5.1.6_0500, MISS 3.2.7.0, vendor cs2).
 *
 * ZERO demo/simulated video frames. Wires:
 * - Xiaomi India (i2.api.io.mi.com) signed HTTPS login & /v2/device/miss_get_vendor (X25519)
 * - SoftAP-bound CS2 UDP 32108 discovery + CS2+TCP (default) / CS2+UDP (fallback)
 * - MISS 3.2.7.0 (0x100 -> 0x101 auth, 0x102 video start, 0x103 stop)
 * - Per-camera HevcDecoderLadder (c2.qti.hevc.decoder -> 2s watchdog -> c2.android.hevc.decoder)
 * - Strictly read-only SIID 4 (SD card) and RDT allowlist (1, 5, 6; blocks 11)
 */
class RealXiaomiProtocolEngine(
    private val networkMonitor: NetworkMonitor,
    private val authClient: XiaomiCloudAuthClient,
    private val onCredentialsUpdated: suspend (List<StoredCameraCredentials>) -> Unit = {},
    private val onSessionUpdated: suspend (XiaomiSession) -> Unit = {}
) : CameraProtocolEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clients = ConcurrentHashMap<String, Cs2MissClient>()
    private val connectJobs = ConcurrentHashMap<String, Job>()
    private val decoders = ConcurrentHashMap<String, HevcDecoderLadder>()
    private val audioPlayers = ConcurrentHashMap<String, LiveOpusAudioPlayer>()
    private val lastStatsEmitMs = ConcurrentHashMap<String, Long>()
    private val lastConnState = ConcurrentHashMap<String, ConnectionState>()
    private val ptzPresetJobs = ConcurrentHashMap<String, Job>()
    private val storedCredsMap = ConcurrentHashMap<String, StoredCameraCredentials>()
    private val handoffJobs = ConcurrentHashMap<String, Job>()
    private val ticketAutoRefreshed = ConcurrentHashMap<String, Boolean>()
    private val reconnectAttempts = ConcurrentHashMap<String, Int>()
    private val autoReconnectJobs = ConcurrentHashMap<String, Job>()
    private val autoReconnectStep = ConcurrentHashMap<String, Int>()
    @Volatile private var autoReconnectSuppressed: Boolean = false
    private val cloudRefreshMutex = Mutex()
    private val rateLimiter = CameraRateLimiter()
    private val rollbackGuard = TemporaryWriteRollbackGuard()
    @Volatile private var activePttCameraId: String? = null
    @Volatile private var lastManualCloudRefreshMs: Long = 0L
    @Volatile private var preferredDecoderMode: DecoderMode = DecoderMode.AUTO_HW_TO_SW
    @Volatile private var activeAlarmJob: Job? = null
    @Volatile private var activeAlarmCameraId: String? = null
    @Volatile private var activeAlarmPacerCancel: (() -> Unit)? = null
    @Volatile private var lastAlarmEndedMs: Long = 0L
    private var alarmCooldownJob: Job? = null

    private val _alarmState = MutableStateFlow(BurglarAlarmState())
    val alarmState: StateFlow<BurglarAlarmState> = _alarmState.asStateFlow()

    private val _cameraStates = MutableStateFlow(defaultConfiguredCameras())
    override val cameraStates: StateFlow<List<CameraDeviceState>> = _cameraStates.asStateFlow()

    @Volatile
    private var activeSession: XiaomiSession? = null

    fun restorePersistedState(session: XiaomiSession?, storedCameras: List<StoredCameraCredentials>) {
        activeSession = session
        if (storedCameras.isEmpty()) {
            _cameraStates.value = defaultConfiguredCameras(hasSession = session != null)
            if (session != null) {
                ConnectionTraceLog.info(
                    TraceTag.AUTH,
                    "Session restored (userId=${session.userId}, region=${session.region}); 0 cached cameras — ready to fetch device_list"
                )
            }
            return
        }
        storedCredsMap.clear()
        val now = formatTimeNow()
        val mapped = storedCameras.mapIndexed { idx, cred ->
            val id = normalizeCameraId(cred.name, cred.did)
            storedCredsMap[id] = cred
            CameraDeviceState(
                id = id,
                did = cred.did,
                displayName = formatTitleCaseCameraName(cred.name.ifBlank { if (idx == 0) "Ground Floor" else "Main Floor" }),
                model = cred.model.ifBlank { "chuangmi.camera.029b06" },
                vendor = cred.vendor.ifBlank { "cs2" },
                p2pId = cred.p2pId,
                lanIp = cred.localIp.ifBlank { "Pending LAN" },
                nightVisionMode = if (id == "groundfloor" || idx == 0) NightVisionMode.GLIMMER_COLOR else NightVisionMode.IR_MONOCHROME,
                connectionState = ConnectionState.OFFLINE,
                activeQuality = StreamQuality.SD_360P,
                isMuted = true,
                transportMode = TransportMode.CS2_TCP,
                lastTimestampText = now,
                statusDetail = if (cred.p2pId.isNotBlank()) "Creds restored • ready" else "Awaiting vendor ticket"
            )
        }
        _cameraStates.value = mapped
        ConnectionTraceLog.info(
            TraceTag.AUTH,
            "Restored ${mapped.size} camera(s) from Tink DataStore (session=${if (session != null) "userId=${session.userId}" else "none"})"
        )
    }

    /**
     * Attaches the Phase 1 [XiaomiSession] and merges refreshed camera credentials in-place
     * without resetting already-LIVE/dialing cameras back to OFFLINE/360p/muted.
     */
    fun attachSessionAndMergeCreds(session: XiaomiSession?, storedCameras: List<StoredCameraCredentials>) {
        activeSession = session
        if (storedCameras.isEmpty()) return
        val incomingById = LinkedHashMap<String, StoredCameraCredentials>()
        storedCameras.forEachIndexed { idx, cred ->
            val id = normalizeCameraId(cred.name, cred.did)
            incomingById[id] = cred
            storedCredsMap[id] = cred
        }
        _cameraStates.update { current ->
            if (current.isEmpty()) {
                val now = formatTimeNow()
                incomingById.entries.mapIndexed { idx, (id, cred) ->
                    CameraDeviceState(
                        id = id,
                        did = cred.did,
                        displayName = formatTitleCaseCameraName(cred.name.ifBlank { if (idx == 0) "Ground Floor" else "Main Floor" }),
                        model = cred.model.ifBlank { "chuangmi.camera.029b06" },
                        vendor = cred.vendor.ifBlank { "cs2" },
                        p2pId = cred.p2pId,
                        lanIp = cred.localIp.ifBlank { "Pending LAN" },
                        nightVisionMode = if (id == "groundfloor" || idx == 0) NightVisionMode.GLIMMER_COLOR else NightVisionMode.IR_MONOCHROME,
                        connectionState = ConnectionState.OFFLINE,
                        activeQuality = StreamQuality.SD_360P,
                        isMuted = true,
                        transportMode = TransportMode.CS2_TCP,
                        lastTimestampText = now,
                        statusDetail = if (cred.p2pId.isNotBlank()) "Creds restored • ready" else "Awaiting vendor ticket"
                    )
                }
            } else {
                val existingById = current.associateBy { it.id }
                val merged = current.map { cam ->
                    val cred = incomingById[cam.id] ?: return@map cam
                    cam.copy(
                        did = cred.did.ifBlank { cam.did },
                        model = cred.model.ifBlank { cam.model },
                        vendor = cred.vendor.ifBlank { cam.vendor },
                        p2pId = cred.p2pId.ifBlank { cam.p2pId },
                        lanIp = if (cam.lanIp.isBlank() || cam.lanIp == "Pending LAN") {
                            cred.localIp.ifBlank { cam.lanIp }
                        } else cam.lanIp
                    )
                }.toMutableList()
                val now = formatTimeNow()
                incomingById.entries.forEachIndexed { idx, (id, cred) ->
                    if (!existingById.containsKey(id)) {
                        merged.add(
                            CameraDeviceState(
                                id = id,
                                did = cred.did,
                                displayName = formatTitleCaseCameraName(cred.name.ifBlank { if (idx == 0) "Ground Floor" else "Main Floor" }),
                                model = cred.model.ifBlank { "chuangmi.camera.029b06" },
                                vendor = cred.vendor.ifBlank { "cs2" },
                                p2pId = cred.p2pId,
                                lanIp = cred.localIp.ifBlank { "Pending LAN" },
                                nightVisionMode = NightVisionMode.IR_MONOCHROME,
                                connectionState = ConnectionState.OFFLINE,
                                activeQuality = StreamQuality.SD_360P,
                                isMuted = true,
                                transportMode = TransportMode.CS2_TCP,
                                lastTimestampText = now,
                                statusDetail = if (cred.p2pId.isNotBlank()) "Creds restored • ready" else "Awaiting vendor ticket"
                            )
                        )
                    }
                }
                merged
            }
        }
        ConnectionTraceLog.info(
            TraceTag.AUTH,
            "Merged Phase 1 session (userId=${session?.userId ?: "none"}) across ${incomingById.size} camera(s) preserving live state"
        )
    }

    /**
     * Seeds frame-1 Home UI immediately from non-sensitive [FastBootCamera] metadata
     * before Tink finishes decrypting on Dispatchers.IO.
     */
    fun seedFastBootCameras(fastBootCams: List<FastBootCamera>) {
        if (fastBootCams.isEmpty() || storedCredsMap.isNotEmpty()) return
        val seeded = fastBootCams.map { cam ->
            val mode = runCatching { NightVisionMode.valueOf(cam.nightModeName) }
                .getOrDefault(NightVisionMode.GLIMMER_COLOR)
            CameraDeviceState(
                id = cam.id,
                did = cam.did,
                displayName = formatTitleCaseCameraName(cam.displayName),
                lanIp = cam.lanIp.ifBlank { "Pending LAN" },
                nightVisionMode = mode,
                connectionState = ConnectionState.RECONNECTING,
                activeQuality = StreamQuality.SD_360P,
                isMuted = true,
                transportMode = TransportMode.CS2_TCP,
                lastTimestampText = "--:--:--",
                statusDetail = "Connecting over CS2+TCP…"
            )
        }
        _cameraStates.value = seeded
    }

    fun cloudRefreshCooldownRemainingSec(): Int {
        val last = lastManualCloudRefreshMs
        if (last <= 0L) return 0
        val elapsedMs = System.currentTimeMillis() - last
        val remainingMs = (MANUAL_CLOUD_REFRESH_COOLDOWN_MS - elapsedMs).coerceAtLeast(0L)
        return ((remainingMs + 999L) / 1000L).toInt()
    }

    suspend fun refreshCamerasFromCloudManual(): Result<String> = withContext(Dispatchers.IO) {
        val remainingSec = cloudRefreshCooldownRemainingSec()
        if (remainingSec > 0) {
            return@withContext Result.failure(
                IllegalStateException("Rate-limit guard active. Try again in ${remainingSec}s.")
            )
        }
        val session = activeSession
            ?: return@withContext Result.failure(IllegalStateException("Sign in to Xiaomi first."))

        lastManualCloudRefreshMs = System.currentTimeMillis()
        ConnectionTraceLog.userAction("Account", "Manual cloud refresh (device_list_page)")
        val fetchRes = cloudRefreshMutex.withLock {
            authClient.fetchDevicesForSession(session)
        }
        if (fetchRes.isFailure) {
            val err = fetchRes.exceptionOrNull()
            ConnectionTraceLog.warn(TraceTag.AUTH, "Manual device_list_page failed: ${err?.message}")
            return@withContext Result.failure(err ?: IllegalStateException("Cloud refresh failed"))
        }
        val result = fetchRes.getOrThrow()
        activeSession = result.session
        if (result.session != session) {
            onSessionUpdated(result.session)
        }
        if (result.devices.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("Cloud returned 0 cameras."))
        }
        val updatedList = applyCloudDevices(result.session, result.devices)
        onCredentialsUpdated(updatedList)
        ConnectionTraceLog.ok(
            TraceTag.AUTH,
            "Manual cloud refresh succeeded (${updatedList.size} camera(s))"
        )
        Result.success("Refreshed ${updatedList.size} camera(s) from Xiaomi Cloud")
    }

    fun applyCloudDevices(session: XiaomiSession, devices: List<XiaomiCloudDevice>): List<StoredCameraCredentials> {
        activeSession = session
        if (devices.isEmpty()) return storedCredsMap.values.toList()
        val cameras = devices.filter { it.model.contains("camera") || it.model.contains("029b06") }
            .ifEmpty { devices }
        val now = formatTimeNow()
        val updatedCreds = mutableListOf<StoredCameraCredentials>()
        val mapped = cameras.take(4).mapIndexed { idx, dev ->
            val id = normalizeCameraId(dev.name, dev.did)
            val existing = storedCredsMap[id]
            val merged = StoredCameraCredentials(
                did = dev.did,
                name = dev.name.ifBlank { if (idx == 0) "GroundFloor" else "MainFloor" },
                model = dev.model.ifBlank { "chuangmi.camera.029b06" },
                localIp = dev.localIp.ifBlank { existing?.localIp.orEmpty() },
                deviceToken = dev.token.ifBlank { existing?.deviceToken.orEmpty() },
                p2pId = existing?.p2pId.orEmpty(),
                vendor = existing?.vendor.orEmpty().ifBlank { "cs2" },
                port = existing?.port ?: Cs2MissClient.CS2_DEFAULT_PORT,
                devicePublicKeyB64 = existing?.devicePublicKeyB64.orEmpty(),
                signB64 = existing?.signB64.orEmpty(),
                clientPublicKeyB64 = existing?.clientPublicKeyB64.orEmpty(),
                clientPrivateKeyB64 = existing?.clientPrivateKeyB64.orEmpty(),
                missSessionKeyB64 = existing?.missSessionKeyB64.orEmpty(),
                crcKey = existing?.crcKey.orEmpty(),
                license = existing?.license.orEmpty(),
                initString = existing?.initString.orEmpty(),
                reqKeyHex = existing?.reqKeyHex.orEmpty(),
                ticketExpiresAtEpochSec = existing?.ticketExpiresAtEpochSec ?: 0L,
                isOnline = dev.isOnline
            )
            storedCredsMap[id] = merged
            updatedCreds.add(merged)
            val nightMode = if (id == "groundfloor" || idx == 0) NightVisionMode.GLIMMER_COLOR else NightVisionMode.IR_MONOCHROME
            CameraDeviceState(
                id = id,
                did = dev.did,
                displayName = formatTitleCaseCameraName(merged.name),
                model = merged.model,
                vendor = merged.vendor,
                p2pId = merged.p2pId,
                lanIp = merged.localIp.ifBlank { "Pending LAN" },
                nightVisionMode = nightMode,
                connectionState = if (dev.isOnline) ConnectionState.RECONNECTING else ConnectionState.OFFLINE,
                activeQuality = StreamQuality.SD_360P,
                isMuted = true,
                transportMode = TransportMode.CS2_TCP,
                lastTimestampText = now,
                statusDetail = if (dev.isOnline) "Fetching vendor ticket…" else "Camera offline in cloud"
            )
        }
        _cameraStates.value = mapped
        return updatedCreds
    }

    fun setDecoderMode(mode: DecoderMode) {
        preferredDecoderMode = mode
        decoders.values.forEach { it.setDecoderMode(mode) }
        ConnectionTraceLog.info(TraceTag.MEDIA, "Decoder mode updated -> ${mode.label}")
    }

    fun getDecoderMode(): DecoderMode = preferredDecoderMode

    fun setAppResumed(resumed: Boolean) {
        decoders.values.forEach { it.isAppResumed = resumed }
    }

    fun getDecoderLadder(cameraId: String): HevcDecoderLadder =
        decoders.getOrPut(cameraId) {
            val camName = _cameraStates.value.firstOrNull { it.id == cameraId }?.displayName ?: cameraId
            HevcDecoderLadder(
                scope = scope,
                label = camName,
                onFirstFrameRendered = {
                    StartupPerfTracker.markCameraFirstFrame(cameraId, camName)
                },
                onTelemetry = { ladderState ->
                    _cameraStates.update { list ->
                        list.map { cam ->
                            if (cam.id == cameraId) {
                                cam.copy(
                                    telemetry = cam.telemetry.copy(
                                        fps = ladderState.liveFps,
                                        bitrateKbps = ladderState.bitrateKbps,
                                        bitrateMbps = ladderState.bitrateKbps / 1024f,
                                        droppedFrames = ladderState.droppedFrames.toInt(),
                                        idrGatePFrameDrops = ladderState.idrGatePFrameDrops,
                                        greenFrameDetections = ladderState.greenFrameCount,
                                        codecExceptionCount = ladderState.codecExceptionCount,
                                        streamGapCount = ladderState.streamGapCount,
                                        lastIdrWaitMs = ladderState.lastIdrWaitMs,
                                        gopDurationSec = ladderState.gopDurationSec,
                                        decoderName = ladderState.activeCodecName,
                                        decoderStage = ladderState.stage.stepNumber,
                                        isHwDecoder = ladderState.isHwDecoder,
                                        csd0Ready = ladderState.csd0Ready,
                                        awaitingIdr = ladderState.awaitingIdr,
                                        lastError = if (ladderState.isRendering && ladderState.lastError == null) {
                                            null
                                        } else {
                                            ladderState.lastError ?: cam.telemetry.lastError
                                        }
                                    )
                                )
                            } else cam
                        }
                    }
                }
            ).apply {
                setDecoderMode(preferredDecoderMode)
            }
        }

    private fun getOrCreateAudioPlayer(cameraId: String, displayName: String): LiveOpusAudioPlayer =
        audioPlayers.getOrPut(cameraId) {
            LiveOpusAudioPlayer(
                scope = scope,
                label = displayName,
                onStatsUpdate = { audioStats ->
                    _cameraStates.update { list ->
                        list.map { cam ->
                            if (cam.id == cameraId) {
                                cam.copy(
                                    telemetry = cam.telemetry.copy(
                                        audioDecodedPackets = audioStats.decodedPackets,
                                        audioPcmBytes = audioStats.pcmBytes,
                                        audioRms = audioStats.lastRms,
                                        audioUnderruns = audioStats.underrunCount
                                    )
                                )
                            } else cam
                        }
                    }
                }
            )
        }

    fun getAudioUnderrunCount(cameraId: String): Int =
        audioPlayers[cameraId]?.stats?.value?.underrunCount ?: 0

    fun startPttSpeaker(cameraId: String? = null): Boolean {
        val targetId = cameraId
            ?: _cameraStates.value.firstOrNull { it.connectionState == ConnectionState.LIVE }?.id
            ?: _cameraStates.value.firstOrNull()?.id
            ?: return false
        val camName = cameraDisplayName(targetId)
        if (_alarmState.value.active) {
            stopBurglarAlarm(_alarmState.value.cameraId)
        }
        ConnectionTraceLog.userAction(camName, "PTT hold (start 0x106)")
        val client = clients[targetId]
        if (client == null || !client.isAuthenticated()) {
            ConnectionTraceLog.warn(TraceTag.MISS, "$camName: PTT deferred — Camera reconnecting…")
            if (storedCredsMap.containsKey(targetId)) {
                launchCameraConnection(targetId)
            }
            return false
        }
        val started = client.startSpeakerSession()
        if (started) {
            activePttCameraId = targetId
        }
        return started
    }

    fun stopPttSpeaker(cameraId: String? = null) {
        val targetId = cameraId ?: activePttCameraId ?: return
        activePttCameraId = null
        val camName = cameraDisplayName(targetId)
        val client = clients[targetId]
        if (client == null || !client.isAuthenticated()) {
            ConnectionTraceLog.info(TraceTag.MISS, "$camName: PTT release skipped (socket disconnected)")
            return
        }
        ConnectionTraceLog.userAction(camName, "PTT release (stop 0x108)")
        client.stopSpeakerSession()
    }

    fun sendPttAlawFrame(alawFrame160: ByteArray): String? {
        val targetId = activePttCameraId ?: return null
        return clients[targetId]?.sendSpeakerAlaw(alawFrame160)
    }

    /**
     * Speaker-safe Burglar Alarm siren (3s / 5s / 10s max, 2s cooldown, mutually exclusive with PTT).
     * Auto-mutes live incoming camera audio, bursts 4 silent lead-in frames (80 ms cushion) then paces
     * 50 pkt/s via monotonic nanoTime deadlines, logs exact pkt/elapsed/write/lockWait metrics,
     * and guarantees MISS 0x108 cleanup only on live sockets.
     */
    fun triggerBurglarAlarm(
        cameraId: String,
        durationSec: Int,
        preset: AlarmPreset = AlarmPreset.KLAXON_HILO,
        customPcmaBytes: ByteArray? = null,
        customLabel: String? = null
    ): Boolean {
        val clampedSec = durationSec.coerceIn(AlarmAndToneSynthesizer.MIN_ALARM_SEC, AlarmAndToneSynthesizer.MAX_ALARM_SEC)
        val camName = cameraDisplayName(cameraId)
        val nowMs = System.currentTimeMillis()
        val cooldownLeftMs = (AlarmAndToneSynthesizer.ALARM_COOLDOWN_MS - (nowMs - lastAlarmEndedMs)).coerceAtLeast(0L)
        if (_alarmState.value.active) {
            ConnectionTraceLog.warn(TraceTag.ALARM, "$camName: Burglar Alarm already active")
            return false
        }
        if (lastAlarmEndedMs > 0L && cooldownLeftMs > 0L) {
            val secLeft = ((cooldownLeftMs + 999L) / 1000L).toInt()
            _alarmState.value = _alarmState.value.copy(cooldownSec = secLeft, error = "Cooling down (${secLeft}s)")
            ConnectionTraceLog.warn(TraceTag.ALARM, "$camName: Burglar Alarm cooldown active (${secLeft}s)")
            return false
        }
        val client = clients[cameraId]
        if (client == null || !client.isAuthenticated()) {
            _alarmState.value = BurglarAlarmState(error = "Camera reconnecting…")
            ConnectionTraceLog.warn(TraceTag.ALARM, "$camName: Alarm deferred — Camera reconnecting…")
            if (storedCredsMap.containsKey(cameraId)) {
                launchCameraConnection(cameraId)
            }
            return false
        }
        // Mutually exclusive with PTT
        if (activePttCameraId != null) {
            stopPttSpeaker(activePttCameraId)
        }
        val presetTraceLabel = if (preset == AlarmPreset.CUSTOM) {
            "custom:${customLabel?.ifBlank { "custom_alarm.pcma" } ?: "custom_alarm.pcma"}"
        } else {
            preset.id
        }
        ConnectionTraceLog.userAction(camName, "Alarm preset=$presetTraceLabel dur=${clampedSec}s")
        activeAlarmCameraId = cameraId
        _alarmState.value = BurglarAlarmState(
            active = true,
            cameraId = cameraId,
            remainingSec = clampedSec,
            totalSec = clampedSec,
            cooldownSec = 0,
            error = null
        )

        activeAlarmJob = scope.launch {
            val startedMs = System.currentTimeMillis()
            var sentPkts = 0
            var totalPkts = clampedSec * 50
            var writeErr: String? = null
            var speakerStarted = false
            val wasMuted = _cameraStates.value.firstOrNull { it.id == cameraId }?.isMuted ?: true
            try {
                // Auto-mute live incoming audio and await TX 0x105 so it never races TX 0x106
                if (!wasMuted) {
                    muteCameraForAlarmAwait(cameraId)
                }
                val toneFrames = if (preset == AlarmPreset.CUSTOM && customPcmaBytes != null && customPcmaBytes.size >= AlarmAndToneSynthesizer.FRAME_SAMPLES) {
                    AlarmAndToneSynthesizer.sliceOrLoopPcmaFrames(customPcmaBytes, clampedSec)
                } else {
                    AlarmAndToneSynthesizer.generateSecuritySirenFrames(clampedSec, preset)
                }
                val preBufferCount = AudioFramePacer.DEFAULT_PRE_BUFFER_FRAMES
                val frames = AlarmAndToneSynthesizer.buildSilenceFrames(preBufferCount) + toneFrames
                totalPkts = frames.size
                speakerStarted = client.startSpeakerSession()
                if (!speakerStarted) {
                    val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                    writeErr = "Speaker 0x107 ACK failed"
                    _alarmState.value = BurglarAlarmState(error = writeErr)
                    ConnectionTraceLog.verifyFail(camName, "Alarm ($presetTraceLabel, ${clampedSec}s)", "RX 0x107 failed", elapsed)
                    return@launch
                }
                client.resetAudioWriteTelemetry()
                val transport = client.activeTransportLabel
                val stats = suspendCancellableCoroutine<AudioFramePacer.PacingStats> { cont ->
                    val handle = AudioFramePacer.startAudioPriorityPacer(
                        threadName = "alarm-pacer-$cameraId",
                        totalFrames = frames.size,
                        preBufferFrames = preBufferCount,
                        preBufferIntervalNs = AudioFramePacer.DEFAULT_PRE_BUFFER_INTERVAL_NS,
                        isStillActive = {
                            when {
                                !client.isAuthenticated() -> "socket disconnected"
                                activeAlarmCameraId != cameraId -> "cancelled"
                                else -> null
                            }
                        },
                        sendFrame = { idx -> client.sendSpeakerAlaw(frames[idx]) },
                        onFrameSent = { idx ->
                            val toneIdx = idx - preBufferCount
                            if (toneIdx >= 0 && toneIdx % 50 == 0) {
                                val rem = (clampedSec - (toneIdx / 50)).coerceAtLeast(1)
                                _alarmState.update {
                                    if (it.active && it.cameraId == cameraId) it.copy(remainingSec = rem) else it
                                }
                            }
                        },
                        onComplete = { result ->
                            if (cont.isActive) cont.resume(result)
                        }
                    )
                    activeAlarmPacerCancel = handle::cancel
                    cont.invokeOnCancellation { handle.cancel() }
                }
                activeAlarmPacerCancel = null
                sentPkts = stats.sentPkts
                writeErr = stats.error
                val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                val (maxSockWriteMs, maxLockWaitMs) = client.audioWriteMaxStatsMs()
                val pacingSummary = "transport=$transport preBuf=${stats.preBufferSent} " +
                    "avgGapMs=${"%.1f".format(Locale.US, stats.avgGapMs)} " +
                    "maxGapMs=${"%.1f".format(Locale.US, stats.maxGapMs)} " +
                    "avgWriteMs=${"%.2f".format(Locale.US, stats.avgWriteMs)} " +
                    "maxWriteMs=${"%.2f".format(Locale.US, stats.maxWriteMs)} " +
                    "sockWriteMaxMs=${"%.2f".format(Locale.US, maxSockWriteMs)} " +
                    "lockWaitMaxMs=${"%.2f".format(Locale.US, maxLockWaitMs)} " +
                    "lateFrames=${stats.lateFrames} clamped=${stats.clampedStalls}"
                if (writeErr != null || sentPkts < totalPkts) {
                    val reason = writeErr ?: "ended early"
                    ConnectionTraceLog.warn(
                        TraceTag.ALARM,
                        "$camName: pkt=$sentPkts/$totalPkts elapsed=${elapsed}ms $pacingSummary writeErr=$reason"
                    )
                    if (reason != "cancelled") {
                        _alarmState.value = BurglarAlarmState(error = "Alarm stopped early ($sentPkts/$totalPkts pkts)")
                    }
                } else {
                    val rate = sentPkts * 1000.0 / elapsed.toDouble()
                    ConnectionTraceLog.verifyOk(
                        camName,
                        "Burglar Alarm ($presetTraceLabel)",
                        "completed (pkts=$sentPkts/$totalPkts rate=${"%.1f".format(Locale.US, rate)}/s $pacingSummary)",
                        elapsed
                    )
                }
            } finally {
                activeAlarmPacerCancel = null
                if (speakerStarted && client.isAuthenticated()) {
                    client.stopSpeakerSession()
                }
                activeAlarmCameraId = null
                activeAlarmJob = null
                lastAlarmEndedMs = System.currentTimeMillis()
                startAlarmCooldownCountdown()
            }
        }
        return true
    }

    fun stopBurglarAlarm(cameraId: String? = null) {
        val target = cameraId ?: activeAlarmCameraId
        activeAlarmCameraId = null
        activeAlarmPacerCancel?.invoke()
        activeAlarmPacerCancel = null
        activeAlarmJob?.cancel()
        activeAlarmJob = null
        if (target != null) {
            val client = clients[target]
            if (client != null && client.isAuthenticated()) {
                client.stopSpeakerSession()
            }
        }
        if (_alarmState.value.active) {
            lastAlarmEndedMs = System.currentTimeMillis()
            startAlarmCooldownCountdown()
        }
    }

    private fun startAlarmCooldownCountdown() {
        alarmCooldownJob?.cancel()
        alarmCooldownJob = scope.launch {
            val totalCooldownSec = (AlarmAndToneSynthesizer.ALARM_COOLDOWN_MS / 1000L).toInt()
            for (sec in totalCooldownSec downTo 1) {
                _alarmState.value = BurglarAlarmState(active = false, cooldownSec = sec)
                delay(1_000L)
            }
            _alarmState.value = BurglarAlarmState()
        }
    }

    /**
     * Labs M5.3 helper: transmits a clean 1-second 440 Hz PCMA8 tone (50 pkt/s).
     */
    suspend fun playTestTone440Hz(cameraId: String): Result<String> = withContext(Dispatchers.IO) {
        val toneFrames = AlarmAndToneSynthesizer.generate440HzToneFrames(durationMs = 1_000)
        val client = clients[cameraId]
        if (client == null || !client.isAuthenticated()) {
            return@withContext Result.success("Offline DSP OK: ${toneFrames.size} PCMA8 frames @ 160B (440 Hz, 50 pkt/s)")
        }
        val preBufferCount = AudioFramePacer.DEFAULT_PRE_BUFFER_FRAMES
        val frames = AlarmAndToneSynthesizer.buildSilenceFrames(preBufferCount) + toneFrames
        if (activePttCameraId != null) stopPttSpeaker(activePttCameraId)
        if (_alarmState.value.active) stopBurglarAlarm(_alarmState.value.cameraId)
        val startedMs = System.currentTimeMillis()
        if (!client.startSpeakerSession()) {
            return@withContext Result.failure(IllegalStateException("Speaker 0x107 ACK failed"))
        }
        client.resetAudioWriteTelemetry()
        val transport = client.activeTransportLabel
        val stats = try {
            suspendCancellableCoroutine<AudioFramePacer.PacingStats> { cont ->
                val handle = AudioFramePacer.startAudioPriorityPacer(
                    threadName = "tone-pacer-$cameraId",
                    totalFrames = frames.size,
                    preBufferFrames = preBufferCount,
                    preBufferIntervalNs = AudioFramePacer.DEFAULT_PRE_BUFFER_INTERVAL_NS,
                    isStillActive = { if (!client.isAuthenticated()) "socket disconnected" else null },
                    sendFrame = { idx -> client.sendSpeakerAlaw(frames[idx]) },
                    onComplete = { result ->
                        if (cont.isActive) cont.resume(result)
                    }
                )
                cont.invokeOnCancellation { handle.cancel() }
            }
        } finally {
            if (client.isAuthenticated()) {
                client.stopSpeakerSession()
            }
        }
        val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
        if (stats.error != null) {
            return@withContext Result.failure(
                IllegalStateException("440 Hz tone interrupted (${stats.sentPkts}/${frames.size}): ${stats.error}")
            )
        }
        val (maxSockWriteMs, maxLockWaitMs) = client.audioWriteMaxStatsMs()
        val rate = stats.sentPkts * 1000.0 / elapsed.toDouble()
        Result.success(
            "440 Hz PCMA8 sent: pkts=${stats.sentPkts} preBuf=${stats.preBufferSent} rate=${"%.1f".format(Locale.US, rate)}/s " +
                "transport=$transport avgGapMs=${"%.1f".format(Locale.US, stats.avgGapMs)} " +
                "maxGapMs=${"%.1f".format(Locale.US, stats.maxGapMs)} " +
                "maxWriteMs=${"%.2f".format(Locale.US, stats.maxWriteMs)} " +
                "sockWriteMaxMs=${"%.2f".format(Locale.US, maxSockWriteMs)} " +
                "lockWaitMaxMs=${"%.2f".format(Locale.US, maxLockWaitMs)} lateFrames=${stats.lateFrames}"
        )
    }

    /**
     * Read-only allowlisted `MISS 0x10B` (`CMD_AUDIO_FORMAT_REQ`) probe for Labs diagnostics.
     */
    suspend fun queryAudioFormat(cameraId: String): Result<String> = withContext(Dispatchers.IO) {
        val client = clients[cameraId]
            ?: return@withContext Result.failure(IllegalStateException("Camera not connected"))
        if (!client.isAuthenticated()) {
            return@withContext Result.failure(IllegalStateException("Camera awaiting MISS 0x101 auth"))
        }
        client.queryAudioFormat()
    }

    fun rollbackPendingTemporaryWrites(cameraId: String) {
        val pending = rollbackGuard.consumeAllForCamera(cameraId)
        pending.forEach { intent ->
            val camName = cameraDisplayName(cameraId)
            ConnectionTraceLog.info(
                TraceTag.MISS,
                "$camName: rolling back SIID ${intent.siid}/PIID ${intent.piid} -> ${intent.originalValue} (${intent.reason})"
            )
            scope.launch {
                writeMiioProperty(
                    cameraId,
                    MiioSpecProperty(
                        siid = intent.siid,
                        piid = intent.piid,
                        name = "Rollback SIID ${intent.siid}",
                        value = intent.originalValue,
                        readOnly = false
                    )
                )
            }
        }
    }

    fun clearSession() {
        autoReconnectSuppressed = true
        autoReconnectJobs.values.forEach { it.cancel() }
        autoReconnectJobs.clear()
        autoReconnectStep.clear()
        stopBurglarAlarm()
        stopPttSpeaker()
        connectJobs.values.forEach { it.cancel() }
        connectJobs.clear()
        ptzPresetJobs.values.forEach { it.cancel() }
        ptzPresetJobs.clear()
        activeSession = null
        storedCredsMap.clear()
        clients.values.forEach { it.stop() }
        clients.clear()
        audioPlayers.values.forEach { it.close() }
        audioPlayers.clear()
        decoders.values.forEach { it.close() }
        decoders.clear()
        lastStatsEmitMs.clear()
        lastConnState.clear()
        _cameraStates.value = defaultConfiguredCameras()
    }

    override suspend fun start() {
        autoReconnectSuppressed = false
        val current = _cameraStates.value
        for (cam in current) {
            if (storedCredsMap.containsKey(cam.id)) {
                launchCameraConnection(cam.id)
            }
        }
    }

    override suspend fun stop() {
        autoReconnectSuppressed = true
        autoReconnectJobs.values.forEach { it.cancel() }
        autoReconnectJobs.clear()
        autoReconnectStep.clear()
        stopBurglarAlarm()
        stopPttSpeaker()
        connectJobs.values.forEach { it.cancel() }
        connectJobs.clear()
        ptzPresetJobs.values.forEach { it.cancel() }
        ptzPresetJobs.clear()
        handoffJobs.values.forEach { it.cancel() }
        handoffJobs.clear()
        _cameraStates.value.forEach { cam ->
            if (rollbackGuard.pendingForCamera(cam.id).isNotEmpty()) {
                rollbackPendingTemporaryWrites(cam.id)
            }
        }
        clients.values.forEach { it.stop() }
        clients.clear()
        audioPlayers.values.forEach { it.release() }
        decoders.values.forEach {
            it.clearPendingQualitySwitch()
            it.releaseDeterministic()
        }
    }

    /**
     * Immediately stops live video streaming (`TX 0x103 video_stop`) and releases MediaCodec
     * decoders when leaving feed screens (`Home`/`CameraControl`/`QuickView2K`) for `Timeline`,
     * `Backup`, or `Labs`, while keeping the authenticated CS2 socket open for RDT 6/5/1.
     */
    suspend fun stopFeedsForNonFeedScreen(screenName: String) = withContext(Dispatchers.IO) {
        stopBurglarAlarm()
        stopPttSpeaker()
        var stoppedCount = 0
        var deadCount = 0
        clients.values.forEach { client ->
            if (!client.isAuthenticated()) {
                deadCount++
            } else {
                try {
                    if (client.pauseVideoForNonFeedScreen()) {
                        stoppedCount++
                    } else {
                        deadCount++
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    deadCount++
                    ConnectionTraceLog.warn(
                        TraceTag.MISS,
                        "stopFeedsForNonFeedScreen($screenName): ${t::class.simpleName}: ${t.message ?: "no detail"}"
                    )
                }
            }
        }
        audioPlayers.values.forEach { it.release() }
        decoders.values.forEach {
            it.clearPendingQualitySwitch()
            it.releaseDeterministic()
        }
        val extra = if (deadCount > 0) " ($deadCount disconnected/skipped)" else ""
        ConnectionTraceLog.info(
            TraceTag.LIFE,
            "Tab -> $screenName: sent TX 0x103 video_stop to $stoppedCount camera(s)$extra"
        )
    }

    /**
     * Ensures a camera has an authenticated local CS2+MISS socket using cached Tink credentials
     * (zero cloud calls). When [startVideo] is false, opens command + RDT channel only.
     */
    suspend fun ensureConnected(
        cameraId: String,
        startVideo: Boolean = true,
        timeoutMs: Long = 8_000L
    ): Boolean {
        val existing = clients[cameraId]
        if (existing != null && existing.isAuthenticated()) {
            return true
        }
        if (!storedCredsMap.containsKey(cameraId) && activeSession == null) {
            return false
        }
        val camName = cameraDisplayName(cameraId)
        ConnectionTraceLog.info(
            TraceTag.CS2,
            "$camName: auto-reconnecting local CS2 (startVideo=$startVideo)…"
        )
        launchCameraConnection(cameraId, forceRefreshVendor = false, autoStartVideo = startVideo)
        val deadlineMs = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadlineMs) {
            val c = clients[cameraId]
            if (c != null && c.isAuthenticated()) {
                return true
            }
            delay(150L)
        }
        return clients[cameraId]?.isAuthenticated() == true
    }

    /**
     * Resumes live video streaming when returning to `Home`, `CameraControl`, or `QuickView2K`.
     */
    suspend fun resumeFeedsForFeedScreen() {
        autoReconnectSuppressed = false
        val current = _cameraStates.value
        var resumedCount = 0
        var reconnectingCount = 0
        for (cam in current) {
            val client = clients[cam.id]
            if (client != null && client.isAuthenticated()) {
                client.resumeVideoForFeedScreen(cam.activeQuality)
                resumedCount++
            } else if (storedCredsMap.containsKey(cam.id)) {
                launchCameraConnection(cam.id)
                reconnectingCount++
            }
        }
        if (resumedCount > 0 || reconnectingCount > 0) {
            ConnectionTraceLog.info(
                TraceTag.LIFE,
                "Tab -> Feed: resumed TX 0x102 on $resumedCount camera(s), reconnecting $reconnectingCount local CS2 socket(s)"
            )
        }
    }

    private fun launchCameraConnection(
        cameraId: String,
        forceRefreshVendor: Boolean = false,
        autoStartVideo: Boolean = true
    ) {
        autoReconnectJobs.remove(cameraId)?.cancel()
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            var cam = _cameraStates.value.firstOrNull { it.id == cameraId } ?: return@launch
            val initialCreds = storedCredsMap[cameraId]
            var session = activeSession

            // If creds are missing/empty (e.g. device_list failed during sign-in), fetch device_list now
            val resolvedInitialCreds: StoredCameraCredentials = if (initialCreds == null || initialCreds.did.isBlank()) {
                if (session == null) {
                    updateCamStatus(cameraId, ConnectionState.OFFLINE, "Sign in to fetch credentials", null)
                    ConnectionTraceLog.warn(TraceTag.AUTH, "$cameraId: cannot connect — no Xiaomi session saved")
                    return@launch
                }
                updateCamStatus(cameraId, ConnectionState.RECONNECTING, "Fetching device_list…", null)
                val fetchedCreds = cloudRefreshMutex.withLock {
                    val alreadyFetched = storedCredsMap[cameraId]
                    if (alreadyFetched != null && alreadyFetched.did.isNotBlank()) {
                        return@withLock alreadyFetched
                    }
                    val active = activeSession ?: session
                    val fetchRes = authClient.fetchDevicesForSession(active)
                    if (fetchRes.isFailure) {
                        val err = fetchRes.exceptionOrNull()
                        updateCamStatus(
                            cameraId,
                            ConnectionState.OFFLINE,
                            "Cloud auth err — check Trace",
                            err?.message
                        )
                        return@withLock null
                    }
                    val result = fetchRes.getOrThrow()
                    activeSession = result.session
                    if (result.session != active) {
                        onSessionUpdated(result.session)
                    }
                    if (result.devices.isEmpty()) {
                        updateCamStatus(
                            cameraId,
                            ConnectionState.OFFLINE,
                            "No cameras found on ${result.session.region.ifBlank { "global" }}",
                            "device_list returned 0 cameras"
                        )
                        return@withLock null
                    }
                    val updatedList = applyCloudDevices(result.session, result.devices)
                    onCredentialsUpdated(updatedList)
                    storedCredsMap[cameraId]
                } ?: return@launch
                session = activeSession
                cam = _cameraStates.value.firstOrNull { it.id == cameraId } ?: cam
                fetchedCreds
            } else {
                initialCreds
            }

            var creds: StoredCameraCredentials = resolvedInitialCreds

            // Strict on-demand miss_get_vendor refresh:
            // reuse cached tickets indefinitely until local MISS 0x101 rejects auth,
            // required ticket keys are missing, or expiry is within 24h AND upstream is online.
            val nowSec = System.currentTimeMillis() / 1000L
            val ticketNearExpiry = creds.ticketExpiresAtEpochSec > 0L &&
                nowSec >= (creds.ticketExpiresAtEpochSec - TICKET_REFRESH_WINDOW_SEC) &&
                networkMonitor.status.value.upstreamValidated
            val ticketMissing = creds.vendor != "cs2" ||
                creds.signB64.isBlank() ||
                creds.clientPrivateKeyB64.isBlank() ||
                creds.devicePublicKeyB64.isBlank()
            val needsVendorFetch = forceRefreshVendor || ticketNearExpiry || ticketMissing
            var ticketRefreshedNow = false
            if (session != null && needsVendorFetch && creds.did.isNotBlank()) {
                val reason = when {
                    forceRefreshVendor -> "MISS 0x101 auth rejected"
                    ticketNearExpiry -> "ticket within 24h of expiry (upstream online)"
                    else -> "ticket missing required CS2 keys"
                }
                ConnectionTraceLog.info(TraceTag.VENDOR, "${creds.name}: refreshing miss_get_vendor ($reason)")
                updateCamStatus(cameraId, ConnectionState.RECONNECTING, "Exchanging miss_get_vendor…", null)
                var activeForVendor = session
                var vendorRes = authClient.fetchMissVendor(
                    session = activeForVendor,
                    did = creds.did,
                    model = creds.model,
                    deviceToken = creds.deviceToken,
                    cameraName = creds.name
                )
                if (vendorRes.isFailure &&
                    XiaomiCloudAuthClient.isAuthExpiredError(vendorRes.exceptionOrNull()) &&
                    activeForVendor.passToken.isNotBlank() &&
                    activeForVendor.userId.isNotBlank()
                ) {
                    val refreshedSession = cloudRefreshMutex.withLock {
                        val latest = activeSession ?: activeForVendor
                        if (latest.serviceToken.isNotBlank() && latest.serviceToken != activeForVendor.serviceToken) {
                            latest
                        } else {
                            ConnectionTraceLog.warn(
                                TraceTag.AUTH,
                                "${creds.name}: miss_get_vendor auth expired; refreshing shared account session via passToken…"
                            )
                            val refreshRes = authClient.refreshSessionWithPassToken(latest)
                            refreshRes.getOrNull()?.also { renewed ->
                                activeSession = renewed
                                onSessionUpdated(renewed)
                            }
                        }
                    }
                    if (refreshedSession != null) {
                        activeForVendor = refreshedSession
                        vendorRes = authClient.fetchMissVendor(
                            session = activeForVendor,
                            did = creds.did,
                            model = creds.model,
                            deviceToken = creds.deviceToken,
                            cameraName = creds.name
                        )
                    }
                }
                val vendorInfo = vendorRes.getOrNull()
                if (vendorInfo != null) {
                    val updated = creds.copy(
                        vendor = vendorInfo.vendor,
                        p2pId = vendorInfo.p2pId.ifBlank { creds.p2pId },
                        port = vendorInfo.port,
                        localIp = vendorInfo.host.ifBlank { creds.localIp },
                        devicePublicKeyB64 = Base64.encodeToString(vendorInfo.devicePublicKey, Base64.NO_WRAP),
                        signB64 = Base64.encodeToString(vendorInfo.sign, Base64.NO_WRAP),
                        clientPublicKeyB64 = Base64.encodeToString(vendorInfo.clientPublicKey, Base64.NO_WRAP),
                        clientPrivateKeyB64 = Base64.encodeToString(vendorInfo.clientPrivateKey, Base64.NO_WRAP),
                        missSessionKeyB64 = Base64.encodeToString(vendorInfo.missSessionKey, Base64.NO_WRAP),
                        crcKey = vendorInfo.crcKey.ifBlank { creds.crcKey },
                        license = vendorInfo.license.ifBlank { creds.license },
                        initString = vendorInfo.initString.ifBlank { creds.initString },
                        reqKeyHex = vendorInfo.reqKeyHex.ifBlank { creds.reqKeyHex },
                        ticketExpiresAtEpochSec = if (vendorInfo.expiresEpochSec > 0L) vendorInfo.expiresEpochSec else creds.ticketExpiresAtEpochSec
                    )
                    creds = updated
                    ticketRefreshedNow = true
                    storedCredsMap[cameraId] = updated
                    onCredentialsUpdated(storedCredsMap.values.toList())
                    _cameraStates.update { list ->
                        list.map {
                            if (it.id == cameraId) it.copy(vendor = updated.vendor, p2pId = updated.p2pId) else it
                        }
                    }
                } else {
                    val err = vendorRes.exceptionOrNull()
                    updateCamStatus(cameraId, ConnectionState.RECONNECTING, "Vendor err: ${err?.message?.take(36)}", err?.message)
                }
            }

            val client = getOrCreateClient(cameraId, cam.displayName)
            client.start(
                creds = creds,
                quality = cam.activeQuality,
                transport = cam.transportMode,
                autoStartVideo = autoStartVideo,
                ticketWasRefreshed = ticketRefreshedNow
            )
        }
        connectJobs.put(cameraId, job)?.cancel()
        job.start()
    }

    private fun getOrCreateClient(cameraId: String, displayName: String): Cs2MissClient =
        clients.getOrPut(cameraId) {
            Cs2MissClient(
                cameraId = cameraId,
                cameraName = displayName,
                networkMonitor = networkMonitor,
                scope = scope,
                onVideoAccessUnit = { data, ptsUs, _ ->
                    getDecoderLadder(cameraId).feedAnnexBFrame(data, ptsUs)
                },
                onOpusAudioFrame = { data, ptsUs, codecId ->
                    getOrCreateAudioPlayer(cameraId, displayName).feedOpusFrame(data, ptsUs, codecId)
                },
                onStatsUpdate = { stats ->
                    if (stats.connectionState == ConnectionState.LIVE) {
                        ticketAutoRefreshed.remove(cameraId)
                        autoReconnectStep.remove(cameraId)
                        autoReconnectJobs.remove(cameraId)?.cancel()
                    }
                    val nowMs = System.currentTimeMillis()
                    val prevState = lastConnState[cameraId]
                    val stateChanged = prevState != stats.connectionState
                    val prevEmitMs = lastStatsEmitMs[cameraId] ?: 0L
                    if (!stateChanged && nowMs - prevEmitMs < TELEMETRY_THROTTLE_MS) {
                        return@Cs2MissClient
                    }
                    lastStatsEmitMs[cameraId] = nowMs
                    lastConnState[cameraId] = stats.connectionState
                    val now = formatTimeNow()
                    _cameraStates.update { list ->
                        list.map { cam ->
                            if (cam.id == cameraId) {
                                val lossPct = if (stats.receivedPackets > 0L) {
                                    (stats.droppedPackets.toFloat() / (stats.receivedPackets + stats.droppedPackets).toFloat()) * 100f
                                } else 0f
                                cam.copy(
                                    lanIp = stats.cameraIp.ifBlank { cam.lanIp },
                                    connectionState = stats.connectionState,
                                    statusDetail = stats.statusDetail,
                                    lastTimestampText = now,
                                    telemetry = cam.telemetry.copy(
                                        latencyMs = when {
                                            stats.latencyMs > 0 -> stats.latencyMs
                                            stats.connectionState == ConnectionState.RECONNECTING -> 0
                                            else -> cam.telemetry.latencyMs
                                        },
                                        packetLossPct = lossPct,
                                        cs2DroppedPackets = stats.droppedPackets,
                                        cs2ReorderedPackets = stats.reorderedPackets,
                                        cs2ReceivedPackets = stats.receivedPackets,
                                        bytesReceived = stats.bytesReceived,
                                        ringBufferUsedSlots = stats.ringBufferUsed,
                                        lastError = stats.lastError ?: cam.telemetry.lastError
                                    )
                                )
                            } else cam
                        }
                    }
                },
                onStreamGap = { reason ->
                    getDecoderLadder(cameraId).notifyStreamGap(reason)
                },
                onAuthRejected = {
                    if (ticketAutoRefreshed.putIfAbsent(cameraId, true) == null) {
                        ConnectionTraceLog.warn(
                            TraceTag.MISS,
                            "$displayName: local MISS 0x101 rejected auth — refreshing miss_get_vendor once and retrying"
                        )
                        launchCameraConnection(cameraId, forceRefreshVendor = true)
                    }
                },
                onSocketClosed = { reason ->
                    scheduleAutoReconnect(cameraId, displayName, reason)
                },
                onPtzTick = { angle, elevation, _ ->
                    if (angle != null || elevation != null) {
                        _cameraStates.update { list ->
                            list.map { cam ->
                                if (cam.id == cameraId) {
                                    cam.copy(
                                        ptzAngle = angle ?: cam.ptzAngle,
                                        ptzElevation = elevation ?: cam.ptzElevation,
                                        ptzMoving = false
                                    )
                                } else cam
                            }
                        }
                    }
                }
            )
        }

    override suspend fun signInXiaomiIndia(email: String, password: String): Result<String> = withContext(Dispatchers.IO) {
        return@withContext when (val res = authClient.startLogin(email, password)) {
            is XiaomiAuthState.Authenticated -> {
                val updatedCreds = applyCloudDevices(res.session, res.devices)
                onCredentialsUpdated(updatedCreds)
                res.devices.forEach { dev -> launchCameraConnection(normalizeCameraId(dev.name, dev.did)) }
                Result.success(res.message)
            }
            is XiaomiAuthState.CaptchaRequired -> Result.failure(IllegalStateException(res.message))
            is XiaomiAuthState.TwoFactorRequired -> Result.failure(IllegalStateException(res.statusMessage))
            is XiaomiAuthState.Error -> Result.failure(IllegalStateException(res.message))
            else -> Result.failure(IllegalStateException("Sign-in cancelled."))
        }
    }

    override suspend fun discoverCamerasOnLan(): DiscoveryResult = withContext(Dispatchers.IO) {
        networkMonitor.refreshNow()
        val net = networkMonitor.status.value
        val softAp = net.softApInetAddress
        val bcastIp = net.softApBroadcastIp.ifBlank { "255.255.255.255" }
        val foundIps = mutableListOf<String>()

        // Probe CS2 UDP 32108 directly (never inserts a throwaway client into `clients`)
        val cs2Reply = Cs2Connection.probeLanDiscovery(
            localIp = softAp,
            broadcastIp = bcastIp,
            knownIp = ""
        )
        if (cs2Reply != null && !foundIps.contains(cs2Reply.cameraIp)) {
            foundIps.add(cs2Reply.cameraIp)
        }

        // Also send miIO UDP 54321 hello bound strictly to SoftAP interface
        val helloPacket = ByteArray(32).apply {
            this[0] = 0x21; this[1] = 0x31; this[2] = 0x00; this[3] = 0x20
            for (i in 4 until 32) this[i] = 0xFF.toByte()
        }
        runCatching {
            val sock = if (softAp != null) DatagramSocket(InetSocketAddress(softAp, 0)) else DatagramSocket()
            sock.use { socket ->
                socket.broadcast = true
                socket.soTimeout = 900
                socket.send(DatagramPacket(helloPacket, helloPacket.size, InetAddress.getByName(bcastIp), MIIO_UDP_PORT))
                val recvBuf = ByteArray(512)
                repeat(4) {
                    val pkt = DatagramPacket(recvBuf, recvBuf.size)
                    runCatching {
                        socket.receive(pkt)
                        pkt.address?.hostAddress?.let { ip ->
                            if (softAp?.hostAddress != ip && !foundIps.contains(ip)) foundIps.add(ip)
                        }
                    }
                }
            }
        }

        val now = formatTimeNow()
        val updated = _cameraStates.value.mapIndexed { idx, cam ->
            val ip = foundIps.getOrNull(idx) ?: cam.lanIp
            cam.copy(
                lanIp = ip,
                connectionState = if (foundIps.isNotEmpty()) ConnectionState.RECONNECTING else ConnectionState.OFFLINE,
                statusDetail = if (foundIps.isNotEmpty()) "LAN endpoint found" else "No reply on $bcastIp",
                lastTimestampText = now
            )
        }
        _cameraStates.value = updated

        val msg = if (foundIps.isEmpty()) {
            "No CS2 (32108) or miIO (54321) reply on ${net.softApInterface} ($bcastIp)."
        } else {
            "Found ${foundIps.size} endpoint(s) on ${net.softApInterface}: ${foundIps.joinToString()}"
        }
        ConnectionTraceLog.info(TraceTag.CS2, "LAN discovery finished: $msg")

        DiscoveryResult(
            foundCount = foundIps.size,
            subnet = net.softApSubnet,
            cameras = updated,
            message = msg
        )
    }

    override suspend fun setCameraMuted(cameraId: String, muted: Boolean) {
        val camName = cameraDisplayName(cameraId)
        ConnectionTraceLog.userAction(camName, if (muted) "Mute audio" else "Unmute audio")
        // Keep live Opus decoding independent of PTT speaker path
        getOrCreateAudioPlayer(cameraId, camName).setMuted(muted)
        clients[cameraId]?.sendMuted(muted)
        _cameraStates.update { list ->
            list.map { if (it.id == cameraId) it.copy(isMuted = muted) else it }
        }
    }

    private suspend fun muteCameraForAlarmAwait(cameraId: String) {
        val camName = cameraDisplayName(cameraId)
        ConnectionTraceLog.userAction(camName, "Mute audio (alarm pre-flight)")
        getOrCreateAudioPlayer(cameraId, camName).setMuted(true)
        clients[cameraId]?.sendMutedAwait(true)
        _cameraStates.update { list ->
            list.map { if (it.id == cameraId) it.copy(isMuted = true) else it }
        }
    }

    override suspend fun requestStreamQuality(cameraId: String, quality: StreamQuality, warmHandoff: Boolean) {
        handoffJobs.remove(cameraId)?.cancel()
        val camName = cameraDisplayName(cameraId)
        val existing = _cameraStates.value.firstOrNull { it.id == cameraId }
        val qualityChanged = existing?.activeQuality != quality
        ConnectionTraceLog.userAction(
            camName,
            if (quality == StreamQuality.UHD_2K) "Enter 2K Quick View (0ms immediate)" else "Switch stream to ${quality.label}"
        )
        _cameraStates.update { list ->
            list.map {
                if (it.id == cameraId) it.copy(activeQuality = quality, warmHandoffSecondsLeft = 0) else it
            }
        }
        if (qualityChanged || warmHandoff || quality == StreamQuality.UHD_2K) {
            getDecoderLadder(cameraId).prepareForQualitySwitch(quality.width, quality.height, quality.label)
        }
        val currentClient = clients[cameraId]
        val dialInFlight = connectJobs[cameraId]?.isActive == true || currentClient?.isConnecting() == true
        if (dialInFlight) {
            currentClient?.setPendingQuality(quality)
            ConnectionTraceLog.info(
                TraceTag.MISS,
                "$camName: handshake in flight — queued quality=${quality.label} without redialing"
            )
            return
        }
        if (currentClient == null || !currentClient.isAuthenticated()) {
            // Reconnect locally and send video_start for the requested quality
            launchCameraConnection(cameraId, forceRefreshVendor = false, autoStartVideo = true)
            return
        }
        // Immediate 0ms 0x102 video_start (always send on explicit 2K entry or quality change)
        currentClient.requestQuality(quality, force = qualityChanged || quality == StreamQuality.UHD_2K)
    }

    private fun scheduleAutoReconnect(cameraId: String, displayName: String, reason: String) {
        if (autoReconnectSuppressed || !storedCredsMap.containsKey(cameraId)) return
        if (autoReconnectJobs[cameraId]?.isActive == true) return
        if (connectJobs[cameraId]?.isActive == true || clients[cameraId]?.isConnecting() == true) return
        val step = autoReconnectStep.getAndIncrement(cameraId)
        val delayMs = AUTO_RECONNECT_DELAYS_MS[step.coerceAtMost(AUTO_RECONNECT_DELAYS_MS.lastIndex)]
        ConnectionTraceLog.info(
            TraceTag.CS2,
            "$displayName: scheduling auto-reconnect in ${delayMs}ms (attempt=${step + 1}, reason=$reason)"
        )
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                delay(delayMs)
                if (autoReconnectSuppressed || !storedCredsMap.containsKey(cameraId)) return@launch
                if (clients[cameraId]?.isAuthenticated() == true || clients[cameraId]?.isConnecting() == true) return@launch
                ConnectionTraceLog.info(TraceTag.CS2, "$displayName: executing auto-reconnect (attempt=${step + 1})")
                launchCameraConnection(cameraId, forceRefreshVendor = false, autoStartVideo = true)
            } finally {
                val self = kotlinx.coroutines.currentCoroutineContext()[Job]
                if (self != null) {
                    autoReconnectJobs.remove(cameraId, self)
                }
            }
        }
        autoReconnectJobs[cameraId] = job
        job.start()
    }

    private fun ConcurrentHashMap<String, Int>.getAndIncrement(key: String): Int =
        compute(key) { _, prev -> (prev ?: 0) + 1 }?.minus(1) ?: 0

    override suspend fun sendPtzCommand(cameraId: String, panDelta: Int, tiltDelta: Int) {
        clients[cameraId]?.sendPtz(panDelta, tiltDelta)
    }

    suspend fun sendPtzStepAndAwaitSettle(cameraId: String, panDelta: Int, tiltDelta: Int): Triple<Int?, Int?, Int?>? {
        val client = clients[cameraId] ?: return null
        _cameraStates.update { list ->
            list.map { if (it.id == cameraId) it.copy(ptzMoving = true) else it }
        }
        val res = client.sendPtzStepAndAwaitSettle(panDelta, tiltDelta)
        _cameraStates.update { list ->
            list.map { if (it.id == cameraId) it.copy(ptzMoving = false) else it }
        }
        return res
    }

    fun cancelPtzPresetMove(cameraId: String) {
        ptzPresetJobs.remove(cameraId)?.cancel()
        _cameraStates.update { list ->
            list.map {
                if (it.id == cameraId) it.copy(ptzMoving = false, ptzPresetProgress = null) else it
            }
        }
    }

    /**
     * Bounded closed-loop move toward saved (targetAngle, targetElevation) using relative
     * MISS 0x112 steps + 0x113 feedback (±3° tolerance, max 18 steps, stall detection, cancelable).
     */
    fun moveToPtzTarget(
        cameraId: String,
        targetAngle: Int,
        targetElevation: Int,
        label: String
    ) {
        cancelPtzPresetMove(cameraId)
        val client = clients[cameraId] ?: return
        val camName = cameraDisplayName(cameraId)
        ConnectionTraceLog.userAction(camName, "PTZ Go to '$label' ($targetAngle°, $targetElevation°)")

        ptzPresetJobs[cameraId] = scope.launch {
            val maxSteps = 18
            val tolerance = 3
            var stalledSteps = 0
            try {
                for (step in 1..maxSteps) {
                    val cam = _cameraStates.value.firstOrNull { it.id == cameraId } ?: break
                    val curAngle = cam.ptzAngle
                    val curElev = cam.ptzElevation
                    if (curAngle == null || curElev == null) {
                        // Probe current position with a zero-wait small query step if unknown
                        val probe = client.sendPtzStepAndAwaitSettle(1, 0, settleTimeoutMs = 700L)
                        if (probe?.first == null || probe.second == null) break
                        continue
                    }
                    val dAngle = targetAngle - curAngle
                    val dElev = targetElevation - curElev
                    if (kotlin.math.abs(dAngle) <= tolerance && kotlin.math.abs(dElev) <= tolerance) {
                        ConnectionTraceLog.verifyOk(
                            camName,
                            "PTZ preset '$label'",
                            "reached ($curAngle°, $curElev°) in ${step - 1} step(s)",
                            1L
                        )
                        break
                    }
                    val (pan, tilt) = if (kotlin.math.abs(dAngle) >= kotlin.math.abs(dElev)) {
                        (if (dAngle > 0) 1 else -1) to 0
                    } else {
                        0 to (if (dElev > 0) 1 else -1)
                    }
                    _cameraStates.update { list ->
                        list.map {
                            if (it.id == cameraId) {
                                it.copy(
                                    ptzMoving = true,
                                    ptzPresetProgress = PtzMoveProgress(
                                        targetLabel = label,
                                        step = step,
                                        maxSteps = maxSteps,
                                        targetAngle = targetAngle,
                                        targetElevation = targetElevation
                                    )
                                )
                            } else it
                        }
                    }
                    val next = client.sendPtzStepAndAwaitSettle(pan, tilt, settleTimeoutMs = 850L)
                    if (next == null) break
                    val newAngle = next.first
                    val newElev = next.second
                    if (newAngle == curAngle && newElev == curElev) {
                        stalledSteps++
                        if (stalledSteps >= 2) {
                            ConnectionTraceLog.warn(
                                TraceTag.MISS,
                                "$camName: PTZ preset '$label' hit mechanical limit/stall at ($curAngle°, $curElev°)"
                            )
                            break
                        }
                    } else {
                        stalledSteps = 0
                    }
                }
            } finally {
                ptzPresetJobs.remove(cameraId)
                _cameraStates.update { list ->
                    list.map {
                        if (it.id == cameraId) it.copy(ptzMoving = false, ptzPresetProgress = null) else it
                    }
                }
            }
        }
    }

    override suspend fun toggleTransportMode(cameraId: String, mode: TransportMode) {
        val attempt = (reconnectAttempts[cameraId] ?: 0) + 1
        reconnectAttempts[cameraId] = attempt
        val camName = cameraDisplayName(cameraId)
        ConnectionTraceLog.userAction(camName, "Switch transport -> ${mode.label}")
        _cameraStates.update { list ->
            list.map { if (it.id == cameraId) it.copy(transportMode = mode) else it }
        }
        ConnectionTraceLog.info(TraceTag.CS2, "$camName: switching transport -> ${mode.label} (probeOffset=$attempt)")
        launchCameraConnection(cameraId)
    }

    override suspend fun runDiagnostics(cameraId: String): DiagnosticRunResult {
        val cam = _cameraStates.value.firstOrNull { it.id == cameraId }
        val telemetry = cam?.telemetry
        val hasUpstream = networkMonitor.status.value.upstreamValidated
        val rdtOk = runCatching { RdtAllowlist.requireAllowed(RdtAllowlist.RDT_BLOCKED_COMMAND_11) }.isFailure
        val isLive = cam?.connectionState == ConnectionState.LIVE
        val fpsOk = (telemetry?.fps ?: 0f) >= 8f
        return DiagnosticRunResult(
            networkPingOk = (telemetry?.latencyMs ?: 0) > 0,
            fpsStabilityOk = fpsOk,
            packetLossOk = (telemetry?.packetLossPct ?: 0f) < 5f,
            cs2StreamOk = isLive && (telemetry?.bytesReceived ?: 0L) > 0L,
            rdtAllowlistOk = rdtOk,
            bandwidthOk = hasUpstream,
            latencyMs = telemetry?.latencyMs ?: 0,
            bitrateMbps = telemetry?.bitrateMbps ?: 0f,
            frameDropPct = telemetry?.packetLossPct ?: 0f,
            cpuLoadPct = telemetry?.cpuLoadPct ?: 0,
            rssiDbm = telemetry?.rssiDbm ?: 0,
            statusText = cam?.statusDetail ?: "No camera session"
        )
    }

    override suspend fun reconnectCamera(cameraId: String) {
        autoReconnectSuppressed = false
        autoReconnectStep.remove(cameraId)
        autoReconnectJobs.remove(cameraId)?.cancel()
        ticketAutoRefreshed.remove(cameraId)
        val attempt = (reconnectAttempts[cameraId] ?: 0) + 1
        reconnectAttempts[cameraId] = attempt
        val camName = cameraDisplayName(cameraId)
        ConnectionTraceLog.userAction(camName, "Manual reconnect")
        ConnectionTraceLog.info(TraceTag.CS2, "$camName: manual reconnect requested (probeOffset=$attempt)")
        launchCameraConnection(cameraId, forceRefreshVendor = false)
    }

    override suspend fun readMiioProperties(cameraId: String): List<MiioSpecProperty> {
        val cam = _cameraStates.value.firstOrNull { it.id == cameraId }
        val cred = storedCredsMap[cameraId]
        return listOf(
            MiioSpecProperty(siid = 1, piid = 1, name = "Model", value = cam?.model ?: cred?.model ?: "unknown", readOnly = true),
            MiioSpecProperty(siid = 1, piid = 2, name = "Vendor", value = cam?.vendor ?: cred?.vendor ?: "unknown", readOnly = true),
            MiioSpecProperty(siid = 1, piid = 3, name = "Transport", value = cam?.transportMode?.label ?: "CS2+TCP", readOnly = true),
            MiioSpecProperty(siid = 1, piid = 4, name = "Link State", value = cam?.connectionState?.name ?: ConnectionState.OFFLINE.name, readOnly = true),
            MiioSpecProperty(siid = 4, piid = 1, name = "SD Card Status", value = "READ_ONLY_GUARDED", readOnly = true)
        )
    }

    override suspend fun writeMiioProperty(cameraId: String, property: MiioSpecProperty): Result<Unit> {
        val camName = cameraDisplayName(cameraId)
        val actionLabel = "MIoT SIID ${property.siid}/PIID ${property.piid}"
        val startedMs = System.currentTimeMillis()
        ConnectionTraceLog.userAction(camName, "Set $actionLabel (${property.name}=${property.value})")
        val policyCheck = runCatching {
            MiioSafetyPolicy.requireAllowedMethod("set_properties")
            MiioSafetyPolicy.requireAllowedWrite(property.siid, property.piid)
        }
        if (policyCheck.isFailure) {
            val err = policyCheck.exceptionOrNull()!!
            val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
            ConnectionTraceLog.verifyFail(camName, actionLabel, err.message ?: "blocked", elapsed)
            return Result.failure(err)
        }
        val err = UnsupportedOperationException("Local miIO property writes over CS2 are unavailable on this bridge.")
        val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
        ConnectionTraceLog.verifyFail(camName, actionLabel, err.message ?: "unsupported", elapsed)
        return Result.failure(err)
    }

    override suspend fun requestRdtCommand(cameraId: String, commandId: Int): Result<ByteArray> = withContext(Dispatchers.IO) {
        val camName = cameraDisplayName(cameraId)
        val startedMs = System.currentTimeMillis()
        ConnectionTraceLog.userAction(camName, "RDT command $commandId")
        val allowed = runCatching { RdtAllowlist.requireAllowed(commandId) }
        if (allowed.isFailure) {
            val err = allowed.exceptionOrNull()!!
            ConnectionTraceLog.verifyFail(camName, "RDT $commandId", err.message ?: "blocked", (System.currentTimeMillis() - startedMs).coerceAtLeast(1L))
            return@withContext Result.failure(err)
        }
        val client = clients[cameraId]
        if (client == null) {
            ConnectionTraceLog.verifyFail(camName, "RDT $commandId", "camera not connected", (System.currentTimeMillis() - startedMs).coerceAtLeast(1L))
            return@withContext Result.failure(IllegalStateException("Camera not connected"))
        }
        val res = client.requestRdtCommand(commandId)
        val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
        if (res.isSuccess) {
            val size = res.getOrNull()?.size ?: 0
            ConnectionTraceLog.info(TraceTag.MISS, "$camName: RDT command $commandId completed (${size}B)")
            ConnectionTraceLog.verifyOk(camName, "RDT $commandId", "received ${size}B", elapsed)
        } else {
            ConnectionTraceLog.verifyFail(camName, "RDT $commandId", res.exceptionOrNull()?.message ?: "failed", elapsed)
        }
        res
    }

    suspend fun fetchRdt6Timeline(cameraId: String): Result<List<RdtProtocol.RdtTimelineRecord>> = withContext(Dispatchers.IO) {
        val camName = cameraDisplayName(cameraId)
        val startedMs = System.currentTimeMillis()
        if (clients[cameraId]?.isAuthenticated() != true) {
            ensureConnected(cameraId, startVideo = false)
        }
        val client = clients[cameraId]
        if (client == null || !client.isAuthenticated()) {
            val err = IllegalStateException("Camera not connected")
            ConnectionTraceLog.verifyFail(camName, "RDT 6 timeline", err.message ?: "disconnected", (System.currentTimeMillis() - startedMs).coerceAtLeast(1L))
            return@withContext Result.failure(err)
        }
        val res = client.requestRdt6Timeline()
        val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
        if (res.isSuccess) {
            val records = res.getOrThrow()
            val gaps = RdtProtocol.detectMissingGaps(records)
            val rangeText = if (records.isNotEmpty()) {
                "${RdtProtocol.formatIstDate(records.first().startSec)}..${RdtProtocol.formatIstDate(records.last().startSec)}"
            } else {
                "empty"
            }
            ConnectionTraceLog.verifyOk(
                camName,
                "RDT 6 timeline",
                "${records.size} entries ($rangeText), ${gaps.size} gap(s) >90s",
                elapsed
            )
        } else {
            ConnectionTraceLog.verifyFail(camName, "RDT 6 timeline", res.exceptionOrNull()?.message ?: "failed", elapsed)
        }
        res
    }

    suspend fun fetchRdt5Thumbnail(
        cameraId: String,
        rdtStartSec: Long,
        verboseTrace: Boolean = false
    ): Result<RdtProtocol.RdtBinaryResult> = withContext(Dispatchers.IO) {
        val camName = cameraDisplayName(cameraId)
        val startedMs = System.currentTimeMillis()
        if (clients[cameraId]?.isAuthenticated() != true) {
            ensureConnected(cameraId, startVideo = false)
        }
        val client = clients[cameraId]
        if (client == null || !client.isAuthenticated()) {
            return@withContext Result.failure(IllegalStateException("Camera not connected"))
        }
        val res = client.requestRdt5Thumbnail(rdtStartSec)
        val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
        if (verboseTrace) {
            res.onSuccess { binary ->
                when (binary) {
                    is RdtProtocol.RdtBinaryResult.Data -> {
                        val validJpeg = RdtProtocol.isValidJpeg(binary.bytes)
                        val kb = binary.bytes.size / 1024.0
                        val kbps = if (binary.elapsedMs > 0L) (binary.bytes.size * 1000.0 / 1024.0) / binary.elapsedMs else 0.0
                        if (validJpeg) {
                            ConnectionTraceLog.verifyOk(
                                camName,
                                "RDT 5 thumb ($rdtStartSec)",
                                "${"%.1f".format(Locale.US, kb)} KB JPEG (${"%.0f".format(Locale.US, kbps)} KB/s)",
                                elapsed
                            )
                        } else {
                            ConnectionTraceLog.verifyFail(
                                camName,
                                "RDT 5 thumb ($rdtStartSec)",
                                "invalid JPEG SOI/EOI (${binary.bytes.size}B)",
                                elapsed
                            )
                        }
                    }
                    is RdtProtocol.RdtBinaryResult.EmptyEntry -> {
                        ConnectionTraceLog.verifyOk(
                            camName,
                            "RDT 5 thumb ($rdtStartSec)",
                            "empty entry (status=${binary.status}) handled gracefully",
                            elapsed
                        )
                    }
                }
            }.onFailure { err ->
                ConnectionTraceLog.verifyFail(camName, "RDT 5 thumb ($rdtStartSec)", err.message ?: "failed", elapsed)
            }
        }
        res
    }

    suspend fun downloadRdt1Clip(
        cameraId: String,
        rdtStartSec: Long,
        destPartFile: java.io.File,
        onProgress: (bytesWritten: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<RdtProtocol.RdtClipDownloadResult> = withContext(Dispatchers.IO) {
        val camName = cameraDisplayName(cameraId)
        val startedMs = System.currentTimeMillis()
        if (clients[cameraId]?.isAuthenticated() != true) {
            ensureConnected(cameraId, startVideo = false)
        }
        val client = clients[cameraId]
        if (client == null || !client.isAuthenticated()) {
            val err = IllegalStateException("Camera not connected")
            ConnectionTraceLog.verifyFail(camName, "RDT 1 clip ($rdtStartSec)", err.message ?: "disconnected", (System.currentTimeMillis() - startedMs).coerceAtLeast(1L))
            return@withContext Result.failure(err)
        }
        val res = client.downloadRdt1ClipToFile(rdtStartSec, destPartFile, onProgress)
        val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
        res.onSuccess { dl ->
            if (dl.isEmptyEntry) {
                ConnectionTraceLog.verifyOk(camName, "RDT 1 clip ($rdtStartSec)", "empty entry (status=${dl.status})", elapsed)
            } else {
                val mb = dl.bytesWritten / (1024.0 * 1024.0)
                ConnectionTraceLog.verifyOk(
                    camName,
                    "RDT 1 clip ($rdtStartSec)",
                    "${"%.2f".format(Locale.US, mb)} MB @ ${"%.2f".format(Locale.US, dl.throughputMbps)} MB/s avgRTT=${"%.1f".format(Locale.US, dl.avgChunkRttMs)}ms cooldowns=${dl.cooldownCount}",
                    elapsed
                )
            }
        }.onFailure { err ->
            ConnectionTraceLog.verifyFail(camName, "RDT 1 clip ($rdtStartSec)", err.message ?: "failed", elapsed)
        }
        res
    }

    suspend fun verify2KSurfaceReplay(cameraId: String): Result<String> = withContext(Dispatchers.IO) {
        val camName = cameraDisplayName(cameraId)
        val startedMs = System.currentTimeMillis()
        ConnectionTraceLog.userAction(camName, "Labs: Test 2K Surface Replay")
        val client = clients[cameraId]
        if (client == null) {
            val err = IllegalStateException("Camera not connected")
            ConnectionTraceLog.verifyFail(camName, "2K Surface Replay", err.message ?: "disconnected", 1L)
            return@withContext Result.failure(err)
        }
        val ladder = getDecoderLadder(cameraId)
        ladder.prepareForQualitySwitch(StreamQuality.UHD_2K.width, StreamQuality.UHD_2K.height, StreamQuality.UHD_2K.label)
        client.requestQuality(StreamQuality.UHD_2K)

        var rendered = false
        var lastState = ladder.state.value
        val deadlineMs = startedMs + 6_500L
        while (System.currentTimeMillis() < deadlineMs) {
            lastState = ladder.state.value
            if (lastState.isRendering && lastState.liveFps >= 0f && lastState.csd0Ready) {
                rendered = true
                break
            }
            delay(150L)
        }
        val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
        val sdOnSw = ladder.isResolutionOnSwFallback(StreamQuality.SD_360P.width, StreamQuality.SD_360P.height)
        val uhdOnSw = ladder.isResolutionOnSwFallback(StreamQuality.UHD_2K.width, StreamQuality.UHD_2K.height)
        val detail = "codec=${lastState.activeCodecName} csd0=${lastState.csd0Ready} idr=${lastState.idrSeen} fps=${"%.1f".format(Locale.US, lastState.liveFps)} 2K_SW=$uhdOnSw 360p_SW=$sdOnSw"
        return@withContext if (rendered) {
            ConnectionTraceLog.verifyOk(camName, "2K Surface Replay", detail, elapsed)
            Result.success(detail)
        } else {
            val msg = "Timed out waiting for rendered 2K frame ($detail)"
            ConnectionTraceLog.verifyFail(camName, "2K Surface Replay", msg, elapsed)
            Result.failure(IllegalStateException(msg))
        }
    }

    /**
     * Local miIO UDP 54321 hello RTT + optional encrypted read-only `miIO.info` uptime query
     * (used by Labs camera safety monitor to detect unexpected reboots).
     */
    suspend fun probeMiioHelloAndUptime(cameraId: String): MiioProbeResult = withContext(Dispatchers.IO) {
        val cam = _cameraStates.value.firstOrNull { it.id == cameraId }
            ?: return@withContext MiioProbeResult(false, -1L, null, "Camera not found")
        val targetIp = cam.lanIp.trim()
        if (targetIp.isBlank() || targetIp == "Pending LAN" || targetIp == "Unavailable") {
            return@withContext MiioProbeResult(false, -1L, null, "Camera IP unavailable")
        }
        val net = networkMonitor.status.value
        val softAp = net.softApInetAddress
        val hello = ByteArray(32).apply {
            this[0] = 0x21; this[1] = 0x31; this[2] = 0x00; this[3] = 0x20
            for (i in 4 until 32) this[i] = 0xFF.toByte()
        }
        val startedMs = System.currentTimeMillis()
        runCatching {
            val sock = if (softAp != null) DatagramSocket(InetSocketAddress(softAp, 0)) else DatagramSocket()
            sock.use { socket ->
                socket.soTimeout = 1500
                val addr = InetAddress.getByName(targetIp)
                socket.send(DatagramPacket(hello, hello.size, addr, MIIO_UDP_PORT))
                val recv = ByteArray(64)
                val pkt = DatagramPacket(recv, recv.size)
                socket.receive(pkt)
                val rtt = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                // Byte 12..15 of miIO hello reply carries device uptime/timestamp in seconds (big-endian)
                val stampSec = if (pkt.length >= 16) {
                    ByteBuffer.wrap(recv, 12, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                } else null
                MiioProbeResult(
                    ok = true,
                    rttMs = rtt,
                    cameraTimestampSec = stampSec,
                    detail = "UDP 54321 reply in ${rtt}ms (stamp=${stampSec ?: "?"}s)"
                )
            }
        }.getOrElse { err ->
            MiioProbeResult(false, -1L, null, err.message ?: err.javaClass.simpleName)
        }
    }

    /**
     * Checks local socket reachability to the camera IP (validates Android 16 RESTRICT_LOCAL_NETWORK status).
     */
    suspend fun checkLocalSocketReachability(cameraId: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cam = _cameraStates.value.firstOrNull { it.id == cameraId }
            ?: return@withContext false to "Camera not found"
        val ip = cam.lanIp.trim()
        if (ip.isBlank() || ip == "Pending LAN" || ip == "Unavailable") {
            return@withContext false to "No RFC 1918 camera IP"
        }
        val softAp = networkMonitor.status.value.softApInetAddress
            ?: return@withContext false to "SoftAP interface unavailable"
        val started = System.currentTimeMillis()
        runCatching {
            val netStatus = networkMonitor.status.value
            val reply = Cs2Connection.probeLanDiscovery(
                localIp = softAp,
                broadcastIp = netStatus.softApBroadcastIp.ifBlank { "255.255.255.255" },
                knownIp = ip
            )
            val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(1L)
            if (reply != null) {
                true to "CS2 32108 reachable via ${softAp.hostAddress} in ${elapsed}ms"
            } else {
                // Fallback check via miIO 54321 hello
                val miio = probeMiioHelloAndUptime(cameraId)
                if (miio.ok) true to "miIO 54321 reachable via ${softAp.hostAddress} in ${miio.rttMs}ms"
                else false to "No reply on 32108 or 54321 (${miio.detail})"
            }
        }.getOrElse { err ->
            false to "Socket blocked/failed: ${err.javaClass.simpleName}: ${err.message}"
        }
    }

    /**
     * Sends a real MISS 0x112 PTZ command and measures round-trip ACK latency (0x113).
     */
    suspend fun measurePtzAck(cameraId: String, panDelta: Int, tiltDelta: Int): Result<Long> = withContext(Dispatchers.IO) {
        val client = clients[cameraId]
            ?: return@withContext Result.failure(IllegalStateException("Camera not connected"))
        val op = PtzCommandHelper.mapDeltaToOperation(panDelta, tiltDelta)
            ?: return@withContext Result.failure(IllegalArgumentException("Invalid PTZ delta"))
        val startedMs = System.currentTimeMillis()
        runCatching {
            val body = PtzCommandHelper.buildPayloadJson(op)
            val reply = client.sendCommand(MissCommands.CMD_MOTOR_REQ, body, expectedOp = MissCommands.CMD_MOTOR_RES)
                ?: throw IllegalStateException("No 0x113 ACK received")
            val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
            val text = String(reply.second, Charsets.UTF_8).trimEnd('\u0000')
            if (!text.contains("\"ret\":0") && !text.contains("\"ret\": 0")) {
                throw IllegalStateException("0x113 returned $text")
            }
            elapsed
        }
    }

    data class MiioProbeResult(
        val ok: Boolean,
        val rttMs: Long,
        val cameraTimestampSec: Long?,
        val detail: String
    )

    private fun cameraDisplayName(cameraId: String): String =
        _cameraStates.value.firstOrNull { it.id == cameraId }?.displayName ?: cameraId

    private fun updateCamStatus(cameraId: String, state: ConnectionState, detail: String, error: String?) {
        _cameraStates.update { list ->
            list.map { cam ->
                if (cam.id == cameraId) {
                    cam.copy(
                        connectionState = state,
                        statusDetail = detail,
                        telemetry = cam.telemetry.copy(lastError = error ?: cam.telemetry.lastError)
                    )
                } else cam
            }
        }
    }

    private fun normalizeCameraId(name: String, did: String): String {
        val lower = name.lowercase(Locale.US)
        return when {
            lower.contains("ground") -> "groundfloor"
            lower.contains("main") -> "mainfloor"
            else -> did.ifBlank { lower.replace(" ", "_") }
        }
    }

    private fun formatTimeNow(): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    companion object {
        const val MIIO_UDP_PORT = 54321
        const val TICKET_REFRESH_WINDOW_SEC = 86_400L // 24 hours
        const val MANUAL_CLOUD_REFRESH_COOLDOWN_MS = 60_000L // 60 seconds
        const val TELEMETRY_THROTTLE_MS = 1_000L // 1 Hz steady-state UI updates (prevents 90Hz jank)

        fun defaultConfiguredCameras(hasSession: Boolean = false): List<CameraDeviceState> {
            val detail = if (hasSession) "Tap retry to fetch devices" else "Sign in to fetch credentials"
            return listOf(
                CameraDeviceState(
                    id = "groundfloor",
                    displayName = "Ground Floor",
                    lanIp = "Pending LAN",
                    nightVisionMode = NightVisionMode.GLIMMER_COLOR,
                    connectionState = ConnectionState.OFFLINE,
                    activeQuality = StreamQuality.SD_360P,
                    isMuted = true,
                    transportMode = TransportMode.CS2_TCP,
                    lastTimestampText = "--:--:--",
                    statusDetail = detail
                ),
                CameraDeviceState(
                    id = "mainfloor",
                    displayName = "Main Floor",
                    lanIp = "Pending LAN",
                    nightVisionMode = NightVisionMode.IR_MONOCHROME,
                    connectionState = ConnectionState.OFFLINE,
                    activeQuality = StreamQuality.SD_360P,
                    isMuted = true,
                    transportMode = TransportMode.CS2_TCP,
                    lastTimestampText = "--:--:--",
                    statusDetail = detail
                )
            )
        }
        private val AUTO_RECONNECT_DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L, 20_000L)
    }
}
