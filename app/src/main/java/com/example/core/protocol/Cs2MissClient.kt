package com.example.core.protocol

import android.util.Base64
import com.example.core.network.NetworkMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class Cs2DiscoveryReply(
    val cameraIp: String,
    val replyPort: Int,
    val rttMs: Int,
    val rawHex: String,
    val p2pIdHint: String = "",
    val uidBytes20: ByteArray = ByteArray(0)
)

data class MissMediaStats(
    val connectionState: ConnectionState,
    val statusDetail: String,
    val cameraIp: String,
    val latencyMs: Int,
    val bytesReceived: Long,
    val ringBufferUsed: Int,
    val droppedPackets: Long = 0L,
    val reorderedPackets: Long = 0L,
    val receivedPackets: Long = 0L,
    val lastError: String? = null
)

/**
 * Pure Kotlin port of `bridge/session.go` over [Cs2Connection] (`cs2/conn.go`).
 *
 * - Default transport: **CS2+TCP** with automatic fallback to **CS2+UDP** if TCP fails
 * - Exact key derivation: NaCl `box.Precompute` (X25519 + HSalsa20)
 * - Exact cipher: ChaCha20 with `iv = [0,0,0,0] + random8ByteNonce`, counter = 0
 * - Exact auth: `0x100` `{"public_key":"<hex>","sign":"<hex>","uuid":"","support_encrypt":0}` -> `0x101` `"result":"success"`
 * - Exact post-auth commands: outer opcode `0x1001`, body = `seal([BE32 op][jsonBody], key)`
 * - Continuous `commands()` drain loop (`ch=0`) and `receive()` media loop (`ch=2`)
 * - Outgoing speaker audio (`ch=3`) using exact #2679 `WritePacket(hdr, payload)` fix
 */
class Cs2MissClient(
    private val cameraId: String,
    private val cameraName: String,
    private val networkMonitor: NetworkMonitor,
    private val scope: CoroutineScope,
    private val onVideoAccessUnit: (data: ByteArray, ptsUs: Long, isIdr: Boolean) -> Unit,
    private val onOpusAudioFrame: (data: ByteArray, ptsUs: Long, codecId: Int) -> Unit,
    private val onStatsUpdate: (MissMediaStats) -> Unit,
    private val onStreamGap: (reason: String) -> Unit = {},
    private val onAuthRejected: () -> Unit = {},
    private val onCloseWithoutDrw: () -> Unit = {},
    private val onSocketClosed: (reason: String) -> Unit = {},
    private val onPtzTick: (angle: Int?, elevation: Int?, ret: Int?) -> Unit = { _, _, _ -> }
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val lifecycleLock = ReentrantLock()
    private val ctrlLock = ReentrantLock()
    private val rdtLock = ReentrantLock()
    private val rateLimiter = CameraRateLimiter()
    private val sessionGeneration = AtomicLong(0L)
    private val running = AtomicBoolean(false)
    private val authVerified = AtomicBoolean(false)
    private val speakerActive = AtomicBoolean(false)
    private val speakerPacketCount = AtomicLong(0L)
    private val speakerTimestampMs = AtomicLong(0L)
    private val speakerSeq = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var speakerStartedAtMs: Long = 0L
    @Volatile private var resetVideoTsFlag: Boolean = false
    private val bytesReceived = AtomicLong(0L)
    private val videoPackets = AtomicLong(0L)
    private val audioPackets = AtomicLong(0L)
    private val firstHevcLogged = AtomicBoolean(false)
    private val firstH264Logged = AtomicBoolean(false)
    private val firstAudioLogged = AtomicBoolean(false)

    @Volatile private var conn: Cs2Connection? = null
    @Volatile private var sessionKey: ByteArray = ByteArray(0)
    @Volatile private var currentQuality: StreamQuality = StreamQuality.SD_360P
    @Volatile private var autoStartVideoOnConnect: Boolean = true
    @Volatile private var videoStartSentForQuality: StreamQuality? = null
    @Volatile private var activeCameraIp: String = ""
    @Volatile private var lastHandshakeMs: Int = 0
    @Volatile private var liveLatencyMs: Int = 0
    @Volatile private var pendingReplyOp: Int = 0
    @Volatile private var pendingReplyFuture: CompletableFuture<Pair<Int, ByteArray>>? = null
    @Volatile private var lastPtzAngle: Int? = null
    @Volatile private var lastPtzElevation: Int? = null
    @Volatile private var ptzUnchangedTicks: Int = 0
    @Volatile private var ptzTickCount: Long = 0L

    private var sessionJob: Job? = null
    private var noVideoWatchdogJob: Job? = null
    private var commandsThread: Thread? = null
    private var receiveThread: Thread? = null
    @Volatile private var lastTicketWasRefreshed: Boolean = false

    fun start(
        creds: StoredCameraCredentials,
        quality: StreamQuality,
        transport: TransportMode,
        autoStartVideo: Boolean = true,
        ticketWasRefreshed: Boolean = false
    ) {
        val myGen: Long
        val oldConn: Cs2Connection?
        val oldJob: Job?
        val oldWatchdog: Job?
        val oldPending: CompletableFuture<Pair<Int, ByteArray>>?
        val oldCmdThread: Thread?
        val oldRxThread: Thread?

        lifecycleLock.withLock {
            myGen = sessionGeneration.incrementAndGet()
            oldConn = conn
            oldJob = sessionJob
            oldWatchdog = noVideoWatchdogJob
            oldPending = pendingReplyFuture
            oldCmdThread = commandsThread
            oldRxThread = receiveThread

            conn = null
            sessionJob = null
            noVideoWatchdogJob = null
            pendingReplyFuture = null
            commandsThread = null
            receiveThread = null

            running.set(true)
            authVerified.set(false)
            speakerActive.set(false)
            lastTicketWasRefreshed = ticketWasRefreshed
            currentQuality = quality
            autoStartVideoOnConnect = autoStartVideo
            videoStartSentForQuality = null
            activeCameraIp = creds.localIp
            lastHandshakeMs = 0
            liveLatencyMs = 0
            bytesReceived.set(0L)
            videoPackets.set(0L)
            audioPackets.set(0L)
            firstHevcLogged.set(false)
            firstH264Logged.set(false)
            firstAudioLogged.set(false)

            sessionJob = scope.launch(Dispatchers.IO) {
                openAndRun(creds, transport, myGen)
            }
        }

        oldWatchdog?.cancel()
        oldJob?.cancel()
        oldPending?.cancel(true)
        runCatching { oldConn?.close() }
        oldCmdThread?.interrupt()
        oldRxThread?.interrupt()
    }

    fun stop() {
        val oldConn: Cs2Connection?
        val oldKey: ByteArray
        val wasAuth: Boolean
        val wasSpeaker: Boolean
        val oldJob: Job?
        val oldWatchdog: Job?
        val oldPending: CompletableFuture<Pair<Int, ByteArray>>?
        val oldCmdThread: Thread?
        val oldRxThread: Thread?

        lifecycleLock.withLock {
            sessionGeneration.incrementAndGet()
            running.set(false)
            wasAuth = authVerified.getAndSet(false)
            wasSpeaker = speakerActive.getAndSet(false)
            oldConn = conn
            oldKey = sessionKey
            oldJob = sessionJob
            oldWatchdog = noVideoWatchdogJob
            oldPending = pendingReplyFuture
            oldCmdThread = commandsThread
            oldRxThread = receiveThread

            conn = null
            sessionJob = null
            noVideoWatchdogJob = null
            pendingReplyFuture = null
            commandsThread = null
            receiveThread = null
            videoStartSentForQuality = null
        }

        oldWatchdog?.cancel()
        oldJob?.cancel()
        oldPending?.cancel(true)
        if (oldConn != null && wasAuth && oldKey.size == 32) {
            if (wasSpeaker) {
                runCatching { sendBestEffortOn(oldConn, oldKey, MissCommands.CMD_SPEAKER_STOP, "") }
            }
            runCatching { sendBestEffortOn(oldConn, oldKey, MissCommands.CMD_VIDEO_STOP, "") }
        }
        runCatching { oldConn?.close() }
        oldCmdThread?.interrupt()
        oldRxThread?.interrupt()
    }

    private fun isGenerationActive(myGen: Long): Boolean =
        running.get() && sessionGeneration.get() == myGen

    private fun sendBestEffortOn(c: Cs2Connection, key: ByteArray, op: Int, bodyJson: String) {
        MissAllowlist.requireAllowed(op)
        val sealed = MissWireCodec.sealCommandBody(op, bodyJson.toByteArray(Charsets.UTF_8), key)
        c.writeCommand(MissWireCodec.CMD_ENCRYPTED_WRAPPER, sealed)
    }

    internal fun beginSessionGenerationForTest(): Long = lifecycleLock.withLock {
        val gen = sessionGeneration.incrementAndGet()
        conn = null
        running.set(true)
        authVerified.set(false)
        lastHandshakeMs = 0
        liveLatencyMs = 0
        gen
    }

    internal fun tryAssignConnectionForTest(myGen: Long, candidate: Cs2Connection?): Boolean =
        lifecycleLock.withLock {
            if (!isGenerationActive(myGen)) return false
            conn = candidate
            true
        }

    internal fun emitStatsForGenerationForTest(myGen: Long, state: ConnectionState, detail: String, error: String?) {
        emitStats(myGen, state, detail, error)
    }

    internal fun dispatchVideoForGenerationForTest(myGen: Long, data: ByteArray, ptsUs: Long, isIdr: Boolean) {
        if (sessionGeneration.get() != myGen) return
        onVideoAccessUnit(data, ptsUs, isIdr)
    }

    internal fun currentConnectionForTest(): Cs2Connection? = conn
    internal fun currentLatencyMsForTest(): Int = liveLatencyMs
    internal fun currentHandshakeMsForTest(): Int = lastHandshakeMs

    fun isAuthenticated(): Boolean = authVerified.get() && running.get() && conn != null

    fun isConnecting(): Boolean = running.get() && !authVerified.get() && sessionJob?.isActive == true

    fun setPendingQuality(quality: StreamQuality) {
        currentQuality = quality
        autoStartVideoOnConnect = true
    }

    /**
     * Atomically transitions a dead/closed CS2 socket (e.g. `CS2 CLOSE (0xF0)`, `EOFException`, `Broken pipe`)
     * to disconnected state so feeds/PTT/Alarm trigger a clean local reconnect instead of writing to a closed socket.
     */
    private fun handleSocketClosed(reason: String, cause: Throwable? = null, myGen: Long = sessionGeneration.get()) {
        val oldConn: Cs2Connection?
        val oldWatchdog: Job?
        val oldPending: CompletableFuture<Pair<Int, ByteArray>>?
        val shouldEmit: Boolean

        lifecycleLock.withLock {
            if (sessionGeneration.get() != myGen) return
            if (!running.compareAndSet(true, false)) {
                authVerified.set(false)
                speakerActive.set(false)
                return
            }
            authVerified.set(false)
            speakerActive.set(false)
            videoStartSentForQuality = null
            oldPending = pendingReplyFuture
            pendingReplyFuture = null
            oldConn = conn
            conn = null
            oldWatchdog = noVideoWatchdogJob
            noVideoWatchdogJob = null
            shouldEmit = true
        }

        oldWatchdog?.cancel()
        oldPending?.cancel(true)
        runCatching { oldConn?.close() }
        if (shouldEmit) {
            ConnectionTraceLog.warn(
                TraceTag.CS2,
                "$cameraName: socket closed ($reason) — marked offline for auto-reconnect"
            )
            emitStats(myGen, ConnectionState.OFFLINE, "Camera disconnected — reconnecting…", cause?.message ?: reason)
            onSocketClosed(reason)
        }
    }

    /**
     * Stops live video (TX 0x103 video_stop) and speaker/audio when leaving feed screens
     * while keeping the authenticated CS2+TCP socket alive for RDT 6/5/1 on Timeline & Labs.
     */
    fun pauseVideoForNonFeedScreen(): Boolean {
        val myGen = sessionGeneration.get()
        val c = conn
        if (!authVerified.get() || !running.get() || c == null) return false
        if (speakerActive.get()) {
            stopSpeakerSession()
        }
        return try {
            sendCommand(MissCommands.CMD_VIDEO_STOP, "", expectedOp = 0)
            if (sessionGeneration.get() == myGen) {
                videoStartSentForQuality = null
                noVideoWatchdogJob?.cancel()
            }
            true
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val detail = "${t.javaClass.simpleName}: ${t.message ?: t.cause?.message ?: "no detail"}"
            val topFrame = t.stackTrace.firstOrNull()?.let { "${it.fileName}:${it.lineNumber}" }.orEmpty()
            if (isSocketClosedError(t)) {
                handleSocketClosed("video_stop socket closed ($detail)", t, myGen)
            } else {
                ConnectionTraceLog.warn(
                    TraceTag.MISS,
                    "$cameraName: video_stop failed ($detail${if (topFrame.isNotEmpty()) " @ $topFrame" else ""}) — keeping CS2 socket open"
                )
            }
            false
        }
    }

    /**
     * Resumes live video (TX 0x102 video_start) when returning to a feed screen.
     */
    fun resumeVideoForFeedScreen(quality: StreamQuality = currentQuality) {
        currentQuality = quality
        val myGen = sessionGeneration.get()
        if (!authVerified.get() || !isGenerationActive(myGen)) return
        scope.launch(Dispatchers.IO) {
            if (!isGenerationActive(myGen)) return@launch
            runCatching { startVideo(quality, force = true) }.onFailure {
                if (isGenerationActive(myGen)) {
                    ConnectionTraceLog.warn(TraceTag.MISS, "$cameraName: resume 0x102 failed: ${it.message}")
                }
            }
        }
    }

    fun requestQuality(quality: StreamQuality, force: Boolean = false) {
        val myGen = sessionGeneration.get()
        val alreadySent = videoStartSentForQuality == quality
        currentQuality = quality
        if (!authVerified.get() || !isGenerationActive(myGen)) return
        if (!force && alreadySent) {
            ConnectionTraceLog.info(TraceTag.MISS, "$cameraName: skipping duplicate 0x102 for ${quality.label}")
            return
        }
        scope.launch(Dispatchers.IO) {
            if (!isGenerationActive(myGen)) return@launch
            runCatching { startVideo(quality, force = force) }.onFailure {
                if (isGenerationActive(myGen)) {
                    ConnectionTraceLog.warn(TraceTag.MISS, "$cameraName: 0x102 quality switch failed: ${it.message}")
                }
            }
        }
    }

    fun sendPtz(panDelta: Int, tiltDelta: Int) {
        val op = PtzCommandHelper.mapDeltaToOperation(panDelta, tiltDelta) ?: return
        val opLabel = PtzCommandHelper.operationLabel(op)
        ConnectionTraceLog.userAction(cameraName, "PTZ $opLabel (op=$op)")
        if (!authVerified.get()) {
            ConnectionTraceLog.verifyFail(cameraName, "PTZ $opLabel", "awaiting MISS 0x101 auth", 0L)
            return
        }
        val rejectReason = rateLimiter.tryAcquirePtz(cameraId)
        if (rejectReason != null) {
            ConnectionTraceLog.warn(TraceTag.MISS, "$cameraName: PTZ 0x112 throttled — $rejectReason")
            return
        }
        scope.launch(Dispatchers.IO) {
            val startedMs = System.currentTimeMillis()
            val body = PtzCommandHelper.buildPayloadJson(op)
            try {
                ConnectionTraceLog.info(TraceTag.MISS, "$cameraName: TX 0x112 PTZ $body")
                val reply = sendCommand(
                    op = MissCommands.CMD_MOTOR_REQ,
                    bodyJson = body,
                    expectedOp = MissCommands.CMD_MOTOR_RES
                )
                val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                if (reply == null) {
                    ConnectionTraceLog.verifyTimeout(cameraName, "PTZ $opLabel", "no 0x113 reply", elapsed)
                    return@launch
                }
                val text = String(reply.second, Charsets.UTF_8).trimEnd('\u0000')
                val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                val ret = obj?.get("ret")?.jsonPrimitive?.intOrNull
                val angleInt = obj?.get("angle")?.jsonPrimitive?.intOrNull
                val elevationInt = obj?.get("elevation")?.jsonPrimitive?.intOrNull
                val angle = angleInt?.toString() ?: obj?.get("angle")?.jsonPrimitive?.contentOrNull ?: "?"
                val elevation = elevationInt?.toString() ?: obj?.get("elevation")?.jsonPrimitive?.contentOrNull ?: "?"
                recordPtzTick(angleInt, elevationInt, ret)
                if (ret == 0) {
                    ConnectionTraceLog.verifyOk(
                        cameraName,
                        "PTZ $opLabel",
                        "0x113 ret=0 angle=$angle elevation=$elevation",
                        elapsed
                    )
                } else {
                    ConnectionTraceLog.verifyFail(
                        cameraName,
                        "PTZ $opLabel",
                        "0x113 ret=${ret ?: "missing"} body=${text.take(96)}",
                        elapsed
                    )
                }
            } catch (_: TimeoutException) {
                val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                ConnectionTraceLog.verifyTimeout(cameraName, "PTZ $opLabel", "0x113 timed out", elapsed)
            } catch (t: Throwable) {
                val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                val cause = t.cause
                if (cause is TimeoutException) {
                    ConnectionTraceLog.verifyTimeout(cameraName, "PTZ $opLabel", "0x113 timed out", elapsed)
                } else {
                    ConnectionTraceLog.verifyFail(cameraName, "PTZ $opLabel", t.message ?: t.javaClass.simpleName, elapsed)
                }
            } finally {
                rateLimiter.releasePtz(cameraId)
            }
        }
    }

    /**
     * Sends a single MISS 0x112 step and waits until 2 consecutive 0x113 ticks report
     * unchanged coordinates (or timeout), returning the latest (angle, elevation, ret).
     */
    suspend fun sendPtzStepAndAwaitSettle(
        panDelta: Int,
        tiltDelta: Int,
        settleTimeoutMs: Long = 900L
    ): Triple<Int?, Int?, Int?>? = withContext(Dispatchers.IO) {
        val op = PtzCommandHelper.mapDeltaToOperation(panDelta, tiltDelta) ?: return@withContext null
        if (!authVerified.get()) return@withContext null
        val rejectReason = rateLimiter.tryAcquirePtz(cameraId)
        if (rejectReason != null) {
            delay(180L)
            if (rateLimiter.tryAcquirePtz(cameraId) != null) return@withContext null
        }
        val baselineTicks = ptzTickCount
        ptzUnchangedTicks = 0
        try {
            val body = PtzCommandHelper.buildPayloadJson(op)
            val reply = sendCommand(
                op = MissCommands.CMD_MOTOR_REQ,
                bodyJson = body,
                expectedOp = MissCommands.CMD_MOTOR_RES
            ) ?: return@withContext null
            val text = String(reply.second, Charsets.UTF_8).trimEnd('\u0000')
            val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            val ret = obj?.get("ret")?.jsonPrimitive?.intOrNull
            val angleInt = obj?.get("angle")?.jsonPrimitive?.intOrNull
            val elevationInt = obj?.get("elevation")?.jsonPrimitive?.intOrNull
            recordPtzTick(angleInt, elevationInt, ret)

            val deadline = System.currentTimeMillis() + settleTimeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (ptzTickCount >= baselineTicks + 2L && ptzUnchangedTicks >= 2) break
                delay(80L)
            }
            Triple(lastPtzAngle, lastPtzElevation, ret)
        } catch (_: Throwable) {
            null
        } finally {
            rateLimiter.releasePtz(cameraId)
        }
    }

    private fun recordPtzTick(angle: Int?, elevation: Int?, ret: Int?) {
        if (angle != null && elevation != null) {
            if (angle == lastPtzAngle && elevation == lastPtzElevation) {
                ptzUnchangedTicks++
            } else {
                ptzUnchangedTicks = 0
                lastPtzAngle = angle
                lastPtzElevation = elevation
            }
            ptzTickCount++
        }
        onPtzTick(angle, elevation, ret)
    }

    val activeTransportLabel: String
        get() = conn?.protocolLabel ?: "UNKNOWN"

    fun sendMuted(muted: Boolean) {
        val actionLabel = if (muted) "Mute audio" else "Unmute audio"
        if (!authVerified.get()) {
            ConnectionTraceLog.verifyFail(cameraName, actionLabel, "not authenticated", 0L)
            return
        }
        scope.launch(Dispatchers.IO) {
            sendMutedBlocking(muted)
        }
    }

    suspend fun sendMutedAwait(muted: Boolean): Boolean {
        val actionLabel = if (muted) "Mute audio" else "Unmute audio"
        if (!authVerified.get()) {
            ConnectionTraceLog.verifyFail(cameraName, actionLabel, "not authenticated", 0L)
            return false
        }
        return withContext(Dispatchers.IO) {
            sendMutedBlocking(muted)
        }
    }

    private fun sendMutedBlocking(muted: Boolean): Boolean {
        val actionLabel = if (muted) "Mute audio" else "Unmute audio"
        val startedMs = System.currentTimeMillis()
        val op = if (muted) MissCommands.CMD_AUDIO_STOP else MissCommands.CMD_AUDIO_START
        return runCatching { sendCommand(op, "", expectedOp = 0) }
            .onSuccess {
                val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                ConnectionTraceLog.info(TraceTag.MISS, "$cameraName: TX 0x${op.toString(16).uppercase()} audio=${if (muted) "mute" else "unmute"}")
                if (muted) {
                    ConnectionTraceLog.verifyOk(cameraName, actionLabel, "TX 0x${op.toString(16).uppercase()} sent", elapsed)
                }
                // For unmute, LiveOpusAudioPlayer emits VERIFIED only once non-zero PCM bytes decode.
            }
            .onFailure {
                val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                ConnectionTraceLog.warn(TraceTag.MISS, "$cameraName: audio toggle error: ${it.message}")
                ConnectionTraceLog.verifyFail(cameraName, actionLabel, it.message ?: "send error", elapsed)
            }
            .isSuccess
    }

    fun startSpeakerSession(): Boolean {
        if (!authVerified.get()) {
            ConnectionTraceLog.verifyFail(cameraName, "PTT start", "awaiting MISS 0x101 auth", 0L)
            return false
        }
        val startedMs = System.currentTimeMillis()
        return try {
            ConnectionTraceLog.info(TraceTag.MISS, "$cameraName: TX 0x106 speaker_start (awaiting 0x107 ACK)")
            val reply = sendCommand(
                op = MissCommands.CMD_SPEAKER_START,
                bodyJson = "",
                expectedOp = MissCommands.CMD_SPEAKER_RES
            )
            val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
            if (reply == null) {
                ConnectionTraceLog.verifyTimeout(cameraName, "PTT speaker start", "no 0x107 ACK received", elapsed)
                return false
            }
            val retCode = if (reply.second.size >= 4) {
                MissWireCodec.readLe32(reply.second, 0)
            } else {
                0
            }
            speakerPacketCount.set(0L)
            speakerTimestampMs.set(0L)
            speakerSeq.set(0)
            speakerStartedAtMs = System.currentTimeMillis()
            speakerActive.set(true)
            ConnectionTraceLog.verifyOk(
                cameraName,
                "PTT speaker start",
                "RX 0x107 ACK len=${reply.second.size}B ret=$retCode",
                elapsed
            )
            true
        } catch (t: Throwable) {
            speakerActive.set(false)
            val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
            val isTimeout = t is TimeoutException || t.cause is TimeoutException
            if (isTimeout) {
                ConnectionTraceLog.verifyTimeout(cameraName, "PTT speaker start", "RX 0x107 timed out", elapsed)
            } else {
                ConnectionTraceLog.verifyFail(cameraName, "PTT speaker start", t.message ?: "0x106 failed", elapsed)
            }
            false
        }
    }

    fun stopSpeakerSession() {
        // Atomic guard ensures TX 0x108 fires strictly ONCE per active speaker session
        if (!speakerActive.compareAndSet(true, false)) return
        val startedMs = System.currentTimeMillis()
        val pkts = speakerPacketCount.getAndSet(0L)
        val durMs = if (speakerStartedAtMs > 0L) (startedMs - speakerStartedAtMs).coerceAtLeast(1L) else 0L
        val ratePps = if (durMs > 0L) pkts * 1000.0 / durMs.toDouble() else 0.0
        speakerStartedAtMs = 0L
        speakerTimestampMs.set(0L)
        speakerSeq.set(0)
        try {
            if (isAuthenticated()) {
                sendCommand(MissCommands.CMD_SPEAKER_STOP, "", expectedOp = 0)
                val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                ConnectionTraceLog.info(TraceTag.MISS, "$cameraName: TX 0x108 speaker_stop (pkts=$pkts rate=${"%.1f".format(ratePps)}/s)")
                ConnectionTraceLog.verifyOk(
                    cameraName,
                    "PTT speaker stop",
                    "TX 0x108 sent • pkts=$pkts rate=${"%.1f".format(ratePps)} pkt/s",
                    elapsed
                )
            } else {
                ConnectionTraceLog.info(
                    TraceTag.MISS,
                    "$cameraName: speaker cleanup skipped TX 0x108 (socket disconnected, pkts=$pkts)"
                )
            }
        } catch (t: Throwable) {
            val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
            if (isSocketClosedError(t)) {
                handleSocketClosed("0x108 Broken pipe", t)
            } else {
                ConnectionTraceLog.verifyFail(cameraName, "PTT speaker stop", t.message ?: "0x108 failed", elapsed)
            }
        }
    }

    /**
     * Exact port of `bridge.Session.SendAudio(codec, data)` using `ch=3` `WritePacket` (#2679 fix).
     * Uses monotonic relative timestamp (+20 ms per 160-sample frame) and sequence counter.
     * Returns null on success, or a short error description if the write failed.
     */
    fun sendSpeakerAlaw(alawFrame160: ByteArray, codec: Int = MissCommands.CODEC_ALAW_8K): String? {
        val c = conn ?: return "socket null"
        val key = sessionKey
        if (!authVerified.get() || !running.get() || !speakerActive.get() || key.size != 32) {
            return "session inactive"
        }
        if (alawFrame160.isEmpty() || alawFrame160.size > 2048) return "invalid frame size (${alawFrame160.size}B)"
        return try {
            val sealed = MissCrypto.seal(alawFrame160, key)
            val tsMs = speakerTimestampMs.getAndAdd(20L)
            val seq = speakerSeq.getAndIncrement()
            val hdr = MissWireCodec.buildAudioTxHeader(sealed.size, codec, timestampMs = tsMs, seq = seq)
            c.writePacket(hdr, sealed)
            speakerPacketCount.incrementAndGet()
            null
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            if (isSocketClosedError(t)) {
                handleSocketClosed("audio write: $msg", t)
            }
            msg
        }
    }

    fun resetAudioWriteTelemetry() {
        conn?.resetAudioWriteStats()
    }

    /** Returns `(maxSocketWriteMs, maxWriteLockWaitMs)` for outgoing `ch=3` audio writes. */
    fun audioWriteMaxStatsMs(): Pair<Double, Double> =
        conn?.audioWriteStatsMs() ?: (0.0 to 0.0)

    /**
     * Read-only allowlisted query of `MISS 0x10B` (`CMD_AUDIO_FORMAT_REQ` -> `0x10C`)
     * so Labs can verify the camera's expected speaker sample rate, codec, and frame size.
     */
    fun queryAudioFormat(): Result<String> {
        if (!authVerified.get()) {
            return Result.failure(IllegalStateException("awaiting MISS 0x101 auth"))
        }
        val startedMs = System.currentTimeMillis()
        return runCatching {
            ConnectionTraceLog.info(TraceTag.MISS, "$cameraName: TX 0x10B audio_format_req (read-only)")
            val reply = sendCommand(
                op = MissCommands.CMD_AUDIO_FORMAT_REQ,
                bodyJson = "",
                expectedOp = MissCommands.CMD_AUDIO_FORMAT_RES
            ) ?: throw TimeoutException("no 0x10C reply received")
            val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
            val bodyBytes = reply.second
            val ascii = String(bodyBytes, Charsets.UTF_8)
                .replace(Regex("[^\\x20-\\x7E]"), ".")
                .take(180)
            val hex = ConnectionTraceLog.hexPrefix(bodyBytes, 0, bodyBytes.size, 32)
            val summary = "op=0x${reply.first.toString(16).uppercase()} len=${bodyBytes.size}B raw=\"$ascii\" hex=$hex"
            ConnectionTraceLog.verifyOk(cameraName, "Audio format (0x10B)", summary, elapsed)
            summary
        }.onFailure { err ->
            val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
            ConnectionTraceLog.warn(TraceTag.MISS, "$cameraName: 0x10B audio format query failed (${elapsed}ms): ${err.message}")
        }
    }

    private fun isSocketClosedError(t: Throwable): Boolean {
        val m = (t.message ?: "").lowercase()
        return t is java.io.EOFException ||
            m.contains("broken pipe") ||
            m.contains("socket closed") ||
            m.contains("connection reset") ||
            m.contains("cs2 close") ||
            m.contains("epipe")
    }

    /**
     * Exact port of `bridge.Session.ProbeRDT`, guarded strictly by [RdtAllowlist] (blocks cmd 11)
     * and [rdtLock] single-flight mutex per camera.
     * Uses [RdtProtocol] for exact 4-byte LE `rdt_start_sec` encoding & 12-byte response header handling.
     */
    fun requestRdtCommand(commandId: Int, body: ByteArray = ByteArray(0)): Result<ByteArray> =
        when (val res = requestRdtBinary(commandId, body, maxBytes = 4 shl 20, idleTimeoutMs = 6000L)) {
            is RdtProtocol.RdtBinaryResult.Data -> Result.success(res.bytes)
            is RdtProtocol.RdtBinaryResult.EmptyEntry -> Result.success(ByteArray(0))
        }.let { r -> r }

    fun requestRdt6Timeline(): Result<List<RdtProtocol.RdtTimelineRecord>> = runCatching {
        when (val res = requestRdtBinary(
            commandId = RdtAllowlist.RDT_TIMELINE_INDEX_LE,
            body = ByteArray(0),
            maxBytes = 4 shl 20,
            idleTimeoutMs = 8000L
        )) {
            is RdtProtocol.RdtBinaryResult.Data -> RdtProtocol.parseRdt6Timeline(res.bytes)
            is RdtProtocol.RdtBinaryResult.EmptyEntry -> emptyList()
        }
    }

    fun requestRdt5Thumbnail(rdtStartSec: Long): Result<RdtProtocol.RdtBinaryResult> = runCatching {
        val body = RdtProtocol.encodeTimestampBody(rdtStartSec)
        requestRdtBinary(
            commandId = RdtAllowlist.RDT_JPEG_THUMB_640X360,
            body = body,
            maxBytes = RdtProtocol.MAX_THUMBNAIL_BYTES,
            idleTimeoutMs = 6000L
        )
    }

    fun requestRdtBinary(
        commandId: Int,
        body: ByteArray = ByteArray(0),
        maxBytes: Int = 4 shl 20,
        idleTimeoutMs: Long = 6000L
    ): RdtProtocol.RdtBinaryResult {
        RdtAllowlist.requireAllowed(commandId)
        val c = conn ?: throw IOException("Camera not connected")
        val key = sessionKey
        if (!authVerified.get() || key.size != 32) throw IOException("Camera session not authenticated")

        val startedMs = System.currentTimeMillis()
        return rdtLock.withLock {
            val req = RdtProtocol.buildRequestFrame(commandId, body)
            c.writeRdt(MissCrypto.seal(req, key))

            val headerBuf = ByteArray(RdtProtocol.RESPONSE_HEADER_SIZE)
            var headerFilled = 0
            var parsedHeader: RdtProtocol.RdtResponseHeader? = null
            var out: java.io.ByteArrayOutputStream? = null
            var payloadReceived = 0

            val maxChunks = ((maxBytes + RdtProtocol.RESPONSE_HEADER_SIZE) / 512).coerceAtLeast(2048)
            var deadlineMs = System.currentTimeMillis() + idleTimeoutMs
            val hardCapMs = System.currentTimeMillis() + 45_000L

            for (chunkIdx in 0 until maxChunks) {
                val now = System.currentTimeMillis()
                if (now > hardCapMs) throw IOException("RDT $commandId exceeded total timeout")
                val left = (deadlineMs - now).coerceAtLeast(100L)
                val chunk = c.readRdt(left)
                deadlineMs = System.currentTimeMillis() + idleTimeoutMs
                val plain = MissCrypto.unseal(chunk, key)
                if (plain.size > RdtProtocol.MAX_PLAINTEXT_CHUNK_BYTES) {
                    throw IOException("Invalid RDT chunk size ${plain.size}")
                }
                var offset = 0
                if (parsedHeader == null) {
                    val needed = RdtProtocol.RESPONSE_HEADER_SIZE - headerFilled
                    val take = minOf(needed, plain.size)
                    System.arraycopy(plain, 0, headerBuf, headerFilled, take)
                    headerFilled += take
                    offset += take
                    if (headerFilled == RdtProtocol.RESPONSE_HEADER_SIZE) {
                        val hdr = RdtProtocol.parseHeader12(headerBuf)
                        if (hdr.commandId != commandId) {
                            throw IOException("Unmatched RDT cmd ${hdr.commandId} != $commandId")
                        }
                        if (hdr.payloadLength < 0 || hdr.payloadLength > maxBytes) {
                            throw IOException("Inconsistent RDT size ${hdr.payloadLength}")
                        }
                        parsedHeader = hdr
                        if (hdr.payloadLength == 0) {
                            val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                            if (hdr.status == 0) {
                                return@withLock RdtProtocol.RdtBinaryResult.EmptyEntry(commandId, hdr.status, elapsed)
                            }
                            throw IOException("RDT $commandId returned empty payload with status=${hdr.status}")
                        }
                        out = java.io.ByteArrayOutputStream(minOf(hdr.payloadLength, 256 * 1024))
                    }
                }
                val hdr = parsedHeader
                if (hdr != null && offset < plain.size) {
                    val remaining = hdr.payloadLength - payloadReceived
                    val copyLen = minOf(plain.size - offset, remaining)
                    if (copyLen > 0) {
                        out!!.write(plain, offset, copyLen)
                        payloadReceived += copyLen
                    }
                    if (payloadReceived == hdr.payloadLength) {
                        val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                        return@withLock RdtProtocol.RdtBinaryResult.Data(out!!.toByteArray(), hdr.status, elapsed)
                    }
                }
            }
            throw IOException("RDT $commandId response exceeded chunk limit")
        }
    }

    /**
     * Streams decrypted RDT 1 MP4 chunks directly to [destPartFile] with incremental SHA-256
     * and an adaptive SoC safety valve (brief 250-1000ms cooldown if chunk RTT drifts).
     * Never buffers multi-MB MP4s in memory.
     */
    fun downloadRdt1ClipToFile(
        rdtStartSec: Long,
        destPartFile: java.io.File,
        onProgress: (bytesWritten: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<RdtProtocol.RdtClipDownloadResult> = runCatching {
        val body = RdtProtocol.encodeTimestampBody(rdtStartSec)
        RdtAllowlist.requireAllowed(RdtAllowlist.RDT_MP4_CLIP)
        val c = conn ?: throw IOException("Camera not connected")
        val key = sessionKey
        if (!authVerified.get() || key.size != 32) throw IOException("Camera session not authenticated")

        destPartFile.parentFile?.mkdirs()
        val startedMs = System.currentTimeMillis()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var cooldownCount = 0
        var rttSumMs = 0L
        var chunkCount = 0L

        rdtLock.withLock {
            val req = RdtProtocol.buildRequestFrame(RdtAllowlist.RDT_MP4_CLIP, body)
            c.writeRdt(MissCrypto.seal(req, key))

            val headerBuf = ByteArray(RdtProtocol.RESPONSE_HEADER_SIZE)
            var headerFilled = 0
            var parsedHeader: RdtProtocol.RdtResponseHeader? = null
            var bytesWritten = 0L
            val hardCapMs = startedMs + 120_000L

            java.io.BufferedOutputStream(java.io.FileOutputStream(destPartFile), 64 * 1024).use { bos ->
                val maxChunks = 65_536
                for (i in 0 until maxChunks) {
                    val nowBefore = System.currentTimeMillis()
                    if (nowBefore > hardCapMs) throw IOException("RDT 1 download timed out after 120s")

                    val chunk = c.readRdt(10_000L)
                    val chunkRtt = (System.currentTimeMillis() - nowBefore).coerceAtLeast(0L)
                    rttSumMs += chunkRtt
                    chunkCount++

                    val plain = MissCrypto.unseal(chunk, key)
                    if (plain.size > RdtProtocol.MAX_PLAINTEXT_CHUNK_BYTES) {
                        throw IOException("Invalid RDT 1 chunk size ${plain.size}")
                    }

                    var offset = 0
                    if (parsedHeader == null) {
                        val needed = RdtProtocol.RESPONSE_HEADER_SIZE - headerFilled
                        val take = minOf(needed, plain.size)
                        System.arraycopy(plain, 0, headerBuf, headerFilled, take)
                        headerFilled += take
                        offset += take
                        if (headerFilled == RdtProtocol.RESPONSE_HEADER_SIZE) {
                            val hdr = RdtProtocol.parseHeader12(headerBuf)
                            if (hdr.commandId != RdtAllowlist.RDT_MP4_CLIP) {
                                throw IOException("Unmatched RDT 1 cmd ${hdr.commandId}")
                            }
                            if (hdr.payloadLength < 0 || hdr.payloadLength > RdtProtocol.MAX_CLIP_BYTES) {
                                throw IOException("Inconsistent RDT 1 size ${hdr.payloadLength}")
                            }
                            parsedHeader = hdr
                            if (hdr.payloadLength == 0) {
                                val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                                return@runCatching RdtProtocol.RdtClipDownloadResult(
                                    isEmptyEntry = true,
                                    status = hdr.status,
                                    bytesWritten = 0L,
                                    sha256Hex = "",
                                    elapsedMs = elapsed,
                                    throughputMbps = 0f,
                                    avgChunkRttMs = if (chunkCount > 0) rttSumMs.toFloat() / chunkCount else 0f,
                                    cooldownCount = cooldownCount
                                )
                            }
                        }
                    }

                    val hdr = parsedHeader
                    if (hdr != null && offset < plain.size) {
                        val remaining = hdr.payloadLength.toLong() - bytesWritten
                        val copyLen = minOf((plain.size - offset).toLong(), remaining).toInt()
                        if (copyLen > 0) {
                            bos.write(plain, offset, copyLen)
                            digest.update(plain, offset, copyLen)
                            bytesWritten += copyLen
                            if (chunkCount % 64L == 0L || bytesWritten == hdr.payloadLength.toLong()) {
                                onProgress(bytesWritten, hdr.payloadLength.toLong())
                            }
                        }
                        if (bytesWritten == hdr.payloadLength.toLong()) {
                            bos.flush()
                            val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
                            val mbps = (bytesWritten / (1024f * 1024f)) / (elapsed / 1000f)
                            val shaHex = PureKotlinCodecs.bytesToHex(digest.digest())
                            return@runCatching RdtProtocol.RdtClipDownloadResult(
                                isEmptyEntry = false,
                                status = hdr.status,
                                bytesWritten = bytesWritten,
                                sha256Hex = shaHex,
                                elapsedMs = elapsed,
                                throughputMbps = mbps,
                                avgChunkRttMs = if (chunkCount > 0) rttSumMs.toFloat() / chunkCount else 0f,
                                cooldownCount = cooldownCount
                            )
                        }
                    }

                    // Adaptive SoC safety valve: brief pause if camera RTT spikes (>250ms per chunk)
                    if (chunkCount % 256L == 0L && chunkRtt > 250L && cooldownCount < 16) {
                        cooldownCount++
                        val sleepMs = if (chunkRtt > 600L) 600L else 250L
                        Thread.sleep(sleepMs)
                    }
                }
                throw IOException("RDT 1 download exceeded chunk limit")
            }
        }
    }

    suspend fun probeLanDiscovery(knownCameraIp: String): Cs2DiscoveryReply? = withContext(Dispatchers.IO) {
        val status = networkMonitor.status.value
        Cs2Connection.probeLanDiscovery(
            localIp = status.softApInetAddress,
            broadcastIp = status.softApBroadcastIp.ifBlank { "255.255.255.255" },
            knownIp = knownCameraIp
        )
    }

    private suspend fun openAndRun(creds: StoredCameraCredentials, requestedTransport: TransportMode, myGen: Long) {
        if (!isGenerationActive(myGen)) return
        val softAp = networkMonitor.status.value.softApInetAddress
        val bcastIp = networkMonitor.status.value.softApBroadcastIp.ifBlank { "255.255.255.255" }
        val ifaceName = networkMonitor.status.value.softApInterface
        val hostIp = creds.localIp.trim()

        if (softAp == null) {
            val msg = "SoftAP interface unavailable — enable phone hotspot."
            ConnectionTraceLog.error(TraceTag.CS2, "$cameraName: $msg")
            emitStats(myGen, ConnectionState.OFFLINE, msg, msg)
            return
        }
        if (hostIp.isBlank() || hostIp == "Pending LAN" || hostIp == "Unavailable") {
            val msg = "Camera IP missing from cloud device list."
            ConnectionTraceLog.error(TraceTag.CS2, "$cameraName: $msg")
            emitStats(myGen, ConnectionState.OFFLINE, msg, msg)
            return
        }
        if (creds.vendor != "cs2" || creds.signB64.isBlank()) {
            val msg = "Missing CS2 ticket — refreshing miss_get_vendor…"
            ConnectionTraceLog.warn(TraceTag.MISS, "$cameraName: $msg")
            emitStats(myGen, ConnectionState.RECONNECTING, msg, null)
            if (sessionGeneration.get() == myGen) onAuthRejected()
            return
        }

        val clientPriv = runCatching { Base64.decode(creds.clientPrivateKeyB64, Base64.DEFAULT) }.getOrDefault(ByteArray(0))
        val clientPub = runCatching { Base64.decode(creds.clientPublicKeyB64, Base64.DEFAULT) }.getOrDefault(ByteArray(0))
        val devPub = runCatching { Base64.decode(creds.devicePublicKeyB64, Base64.DEFAULT) }.getOrDefault(ByteArray(0))
        val sign = runCatching { Base64.decode(creds.signB64, Base64.DEFAULT) }.getOrDefault(ByteArray(0))
        if (clientPriv.size != 32 || clientPub.size != 32 || devPub.size != 32 || sign.isEmpty()) {
            val msg = "Invalid CS2 ticket keys (priv=${clientPriv.size} pub=${clientPub.size} dev=${devPub.size} sign=${sign.size})"
            ConnectionTraceLog.error(TraceTag.MISS, "$cameraName: $msg")
            emitStats(myGen, ConnectionState.OFFLINE, msg, msg)
            return
        }

        // Exact NaCl box.Precompute(&key, device_public, client_private)
        val key = try {
            MissCrypto.boxPrecompute(devPub, clientPriv)
        } catch (t: Throwable) {
            ConnectionTraceLog.error(TraceTag.MISS, "$cameraName: box.Precompute failed", t)
            emitStats(myGen, ConnectionState.OFFLINE, "Invalid device public key", t.message)
            return
        }

        val startMs = System.currentTimeMillis()
        com.example.core.data.StartupPerfTracker.markCameraDial(cameraName)
        emitStats(myGen, ConnectionState.RECONNECTING, "Dialing ${requestedTransport.label}…", null)
        ConnectionTraceLog.info(
            TraceTag.CS2,
            "$cameraName: dialing ${requestedTransport.label} local=$ifaceName(${softAp.hostAddress}) bcast=$bcastIp -> $hostIp (uid=${creds.p2pId.ifBlank { "any" }})"
        )

        val dialed = try {
            dialWithFallback(softAp, bcastIp, hostIp, requestedTransport, creds.p2pId)
        } catch (t: Throwable) {
            if (!isGenerationActive(myGen)) return
            val msg = "CS2 dial failed: ${t.message}"
            ConnectionTraceLog.error(TraceTag.CS2, "$cameraName: $msg")
            emitStats(myGen, ConnectionState.OFFLINE, msg, t.message)
            return
        }

        val attached = lifecycleLock.withLock {
            if (!isGenerationActive(myGen)) {
                false
            } else {
                sessionKey = key
                conn = dialed
                true
            }
        }
        if (!attached) {
            runCatching { dialed.close() }
            return
        }

        try {
            // Exact MISS 0x100 auth handshake over channel 0 (unencrypted)
            val authReqJson = MissWireCodec.buildAuthRequestJson(
                clientPublicHex = PureKotlinCodecs.bytesToHex(clientPub),
                signHex = PureKotlinCodecs.bytesToHex(sign)
            )
            emitStats(myGen, ConnectionState.RECONNECTING, "${dialed.protocolLabel} • MISS 0x100 auth…", null)
            ConnectionTraceLog.info(
                TraceTag.MISS,
                "$cameraName: TX 0x100 auth (${dialed.protocolLabel}) len=${authReqJson.size}B"
            )
            MissAllowlist.requireAllowed(MissCommands.CMD_AUTH_REQ)
            dialed.setSoTimeout(6000)
            val authStartNs = System.nanoTime()
            dialed.writeCommand(MissCommands.CMD_AUTH_REQ, authReqJson)

            val (respOp, respBytes) = dialed.readCommand(timeoutMs = 6000L)
            val authRttMs = ((System.nanoTime() - authStartNs) / 1_000_000L).toInt().coerceIn(1, 30_000)

            if (!isGenerationActive(myGen)) {
                runCatching { dialed.close() }
                return
            }

            val respText = String(respBytes, Charsets.UTF_8).trimEnd('\u0000')
            val parsedObj = runCatching { json.parseToJsonElement(respText).jsonObject }.getOrNull()
            val resultStr = parsedObj?.get("result")?.jsonPrimitive?.contentOrNull.orEmpty()
            val retStr = parsedObj?.get("ret")?.jsonPrimitive?.contentOrNull.orEmpty()

            if (respOp != MissCommands.CMD_AUTH_RES || resultStr != "success") {
                val nowSec = System.currentTimeMillis() / 1000L
                val expSec = creds.ticketExpiresAtEpochSec
                val expiredDiag = when {
                    expSec <= 0L -> "exp=unknown"
                    nowSec >= expSec -> "exp=EXPIRED(${nowSec - expSec}s ago)"
                    else -> "exp=VALID(${expSec - nowSec}s left)"
                }
                val hasKey = creds.missSessionKeyB64.isNotBlank()
                val msg = "MISS auth rejected op=0x${respOp.toString(16)} result=$resultStr ret=$retStr"
                ConnectionTraceLog.error(
                    TraceTag.MISS,
                    "$cameraName: $msg $expiredDiag sessionKeyPresent=$hasKey body=${respText.take(120)}"
                )
                emitStats(myGen, ConnectionState.OFFLINE, msg, msg)
                lifecycleLock.withLock {
                    if (sessionGeneration.get() == myGen && conn === dialed) {
                        conn = null
                    }
                }
                runCatching { dialed.close() }
                if (respOp == MissCommands.CMD_AUTH_RES && sessionGeneration.get() == myGen) onAuthRejected()
                return
            }

            dialed.setSoTimeout(0)
            val handshakeTotalMs = (System.currentTimeMillis() - startMs).toInt().coerceAtLeast(1)

            val startedLoops = lifecycleLock.withLock {
                if (!isGenerationActive(myGen)) {
                    false
                } else {
                    lastHandshakeMs = handshakeTotalMs
                    liveLatencyMs = authRttMs
                    authVerified.set(true)
                    commandsThread = Thread({ runCommandsLoop(dialed, key, myGen) }, "miss-cmd-$cameraId-g$myGen").apply {
                        isDaemon = true
                        start()
                    }
                    receiveThread = Thread({ runReceiveLoop(dialed, key, myGen) }, "miss-rx-$cameraId-g$myGen").apply {
                        isDaemon = true
                        start()
                    }
                    true
                }
            }
            if (!startedLoops) {
                runCatching { dialed.close() }
                return
            }

            com.example.core.data.StartupPerfTracker.markCameraMiss101(cameraName, cacheHit = !lastTicketWasRefreshed)
            ConnectionTraceLog.ok(
                TraceTag.MISS,
                "$cameraName: RX 0x101 auth OK (${dialed.protocolLabel}, rtt=${authRttMs}ms, handshake=${handshakeTotalMs}ms) body=${respText.take(120)}"
            )
            emitStats(myGen, ConnectionState.LIVE, "MISS 0x101 OK • starting ${currentQuality.label}", null)

            if (autoStartVideoOnConnect) {
                // Send encrypted 0x102 video_start (outer 0x1001, seal([BE32 0x102][json], key))
                startVideo(currentQuality, force = true)
                val watchdog = scope.launch(Dispatchers.IO) {
                    delay(2500L)
                    if (!isGenerationActive(myGen)) return@launch
                    if (autoStartVideoOnConnect && authVerified.get() && videoPackets.get() == 0L) {
                        ConnectionTraceLog.warn(
                            TraceTag.MISS,
                            "$cameraName: no HEVC frame 2.5s after 0x102 — re-sending video_start once"
                        )
                        runCatching { startVideo(currentQuality, force = true) }.onFailure { err ->
                            if (isGenerationActive(myGen)) {
                                ConnectionTraceLog.warn(
                                    TraceTag.MISS,
                                    "$cameraName: retry video_start failed: ${err.message}"
                                )
                            }
                        }
                    }
                    delay(5500L)
                    if (!isGenerationActive(myGen)) return@launch
                    val isGroundFloor = cameraId.equals("groundfloor", ignoreCase = true) ||
                        cameraName.equals("Ground Floor", ignoreCase = true)
                    if (isGroundFloor && autoStartVideoOnConnect && authVerified.get() && videoPackets.get() == 0L) {
                        ConnectionTraceLog.warn(
                            TraceTag.MISS,
                            "$cameraName: still 0 HEVC packets 8s after 0x102 retry — triggering clean socket reconnect"
                        )
                        handleSocketClosed("no HEVC video 8s after 0x102", null, myGen)
                    }
                }
                val cancelImmediately = lifecycleLock.withLock {
                    if (!isGenerationActive(myGen)) {
                        true
                    } else {
                        noVideoWatchdogJob?.cancel()
                        noVideoWatchdogJob = watchdog
                        false
                    }
                }
                if (cancelImmediately) watchdog.cancel()
            } else {
                ConnectionTraceLog.info(
                    TraceTag.MISS,
                    "$cameraName: connected in RDT-only mode (skipped TX 0x102 video_start)"
                )
                emitStats(myGen, ConnectionState.LIVE, "${dialed.protocolLabel} • RDT ready (video idle)", null)
            }
        } catch (t: Throwable) {
            if (isGenerationActive(myGen)) {
                val msg = "MISS handshake error: ${t.message}"
                ConnectionTraceLog.error(TraceTag.MISS, "$cameraName: $msg")
                emitStats(myGen, ConnectionState.OFFLINE, msg, t.message)
                lifecycleLock.withLock {
                    if (sessionGeneration.get() == myGen && conn === dialed) {
                        conn = null
                    }
                }
                // Do NOT refresh miss_get_vendor on socket timeouts / TCP resets — keep cached tickets!
            }
            runCatching { dialed.close() }
        }
    }

    private suspend fun dialWithFallback(
        softAp: java.net.Inet4Address,
        bcastIp: String,
        hostIp: String,
        requested: TransportMode,
        p2pId: String
    ): Cs2Connection {
        if (requested == TransportMode.CS2_TCP) {
            var lastTcpErr: Throwable? = null
            for (attempt in 1..2) {
                try {
                    return Cs2Connection.dial(softAp, bcastIp, hostIp, useTcp = true, expectedP2pId = p2pId, cameraName = cameraName)
                } catch (tcpErr: Throwable) {
                    lastTcpErr = tcpErr
                    if (attempt == 1) {
                        ConnectionTraceLog.warn(
                            TraceTag.CS2,
                            "$cameraName: CS2+TCP dial attempt 1 failed (${tcpErr.message}); retrying TCP before UDP fallback"
                        )
                        delay(300L)
                    }
                }
            }
            ConnectionTraceLog.warn(
                TraceTag.CS2,
                "$cameraName: CS2+TCP failed after retry (${lastTcpErr?.message}); falling back to CS2+UDP"
            )
            return Cs2Connection.dial(softAp, bcastIp, hostIp, useTcp = false, expectedP2pId = p2pId, cameraName = cameraName)
        }
        return Cs2Connection.dial(softAp, bcastIp, hostIp, useTcp = false, expectedP2pId = p2pId, cameraName = cameraName)
    }

    /**
     * Continuous `ReadCommand()` drain loop matching `bridge/session.go` `commands()`.
     */
    private fun runCommandsLoop(c: Cs2Connection, key: ByteArray, myGen: Long) {
        try {
            while (isGenerationActive(myGen)) {
                var (op, body) = c.readCommand(timeoutMs = 0L)
                if (!isGenerationActive(myGen)) return
                if (op == MissWireCodec.CMD_ENCRYPTED_WRAPPER) {
                    val unsealed = try {
                        MissWireCodec.unsealCommandBody(body, key)
                    } catch (_: Throwable) {
                        continue
                    }
                    op = unsealed.first
                    body = unsealed.second
                }
                val text = String(body, Charsets.UTF_8).trimEnd('\u0000')
                ConnectionTraceLog.info(
                    TraceTag.MISS,
                    "$cameraName: RX cmd=0x${op.toString(16).uppercase()} len=${body.size}B" +
                        if (text.startsWith("{")) " json=${text.take(96)}" else ""
                )
                if (op == MissCommands.CMD_MOTOR_RES && text.startsWith("{")) {
                    val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                    val ret = obj?.get("ret")?.jsonPrimitive?.intOrNull
                    val angleInt = obj?.get("angle")?.jsonPrimitive?.intOrNull
                    val elevationInt = obj?.get("elevation")?.jsonPrimitive?.intOrNull
                    recordPtzTick(angleInt, elevationInt, ret)
                }
                if (pendingReplyOp == op) {
                    pendingReplyFuture?.complete(op to body)
                }
            }
        } catch (t: Throwable) {
            if (isGenerationActive(myGen)) {
                val msg = t.message ?: t.javaClass.simpleName
                ConnectionTraceLog.warn(TraceTag.MISS, "$cameraName: cmd loop stopped: $msg")
                handleSocketClosed("cmd loop: $msg", t, myGen)
            }
        }
    }

    /**
     * Continuous media receive loop matching `bridge/session.go` `receive()` on channel 2.
     */
    private fun runReceiveLoop(c: Cs2Connection, key: ByteArray, myGen: Long) {
        var lastVideoTsMs = -1L
        var lastDroppedCount = c.dropped.get()
        var lastLiveStatsEmitMs = System.currentTimeMillis()
        var lastPingRefreshMs = lastLiveStatsEmitMs
        try {
            while (isGenerationActive(myGen)) {
                val (hdr, sealedPayload) = c.readPacket()
                if (!isGenerationActive(myGen)) return
                val currentDropped = c.dropped.get()
                if (currentDropped > lastDroppedCount) {
                    val delta = currentDropped - lastDroppedCount
                    lastDroppedCount = currentDropped
                    if (sessionGeneration.get() == myGen) {
                        onStreamGap("CS2 dropped +$delta packet(s)")
                    }
                }
                val plain = MissCrypto.unseal(sealedPayload, key)
                val total = bytesReceived.addAndGet(plain.size.toLong())
                val codec = MissWireCodec.readLe32(hdr, 4)
                val tsMs = MissWireCodec.readLe32(hdr, 8).toLong() and 0xFFFFFFFFL
                val ptsUs = if (tsMs > 0L) tsMs * 1000L else System.nanoTime() / 1000L

                val nowMs = System.currentTimeMillis()
                if (c.isTcp && nowMs - lastPingRefreshMs >= 5_000L) {
                    lastPingRefreshMs = nowMs
                    c.sendKeepalivePing()
                }

                when (codec) {
                    MissCommands.CODEC_HEVC -> {
                        if (plain.size < 8 || !com.example.core.media.HevcGateMath.startsWithAnnexBStartCode(plain)) {
                            if (sessionGeneration.get() == myGen) {
                                onStreamGap("truncated/malformed HEVC frame (${plain.size}B)")
                            }
                            continue
                        }
                        if (resetVideoTsFlag) {
                            resetVideoTsFlag = false
                            lastVideoTsMs = -1L
                        }
                        if (lastVideoTsMs > 0L && tsMs > 0L) {
                            val dt = tsMs - lastVideoTsMs
                            if (dt < -1000L || dt > 3000L) {
                                if (sessionGeneration.get() == myGen) {
                                    onStreamGap("HEVC timestamp discontinuity dt=${dt}ms")
                                }
                            }
                        }
                        if (tsMs > 0L) lastVideoTsMs = tsMs
                        val vCount = videoPackets.incrementAndGet()
                        val summary = MissWireCodec.inspectHevcNals(plain)
                        if (firstHevcLogged.compareAndSet(false, true)) {
                            ConnectionTraceLog.ok(
                                TraceTag.MEDIA,
                                "$cameraName: FIRST HEVC FRAME (${c.protocolLabel}) len=${plain.size}B VPS=${summary.vpsCount} SPS=${summary.spsCount} PPS=${summary.ppsCount} IDR=${summary.idrCount} ts=${tsMs}"
                            )
                        }
                        if (sessionGeneration.get() != myGen) return
                        onVideoAccessUnit(plain, ptsUs, summary.isKeyframe)
                        if (vCount == 1L || vCount % 30L == 0L || (nowMs - lastLiveStatsEmitMs) >= 5_000L) {
                            lastLiveStatsEmitMs = nowMs
                            emitStats(
                                myGen,
                                ConnectionState.LIVE,
                                "${c.protocolLabel} • ${currentQuality.label} (${total / 1024} KB)",
                                null
                            )
                        }
                    }
                    MissCommands.CODEC_H264 -> {
                        if (firstH264Logged.compareAndSet(false, true)) {
                            ConnectionTraceLog.ok(TraceTag.MEDIA, "$cameraName: H.264 frame len=${plain.size}B")
                        }
                        if (sessionGeneration.get() != myGen) return
                        onVideoAccessUnit(plain, ptsUs, false)
                    }
                    else -> {
                        val aCount = audioPackets.incrementAndGet()
                        if (firstAudioLogged.compareAndSet(false, true)) {
                            ConnectionTraceLog.ok(TraceTag.MEDIA, "$cameraName: first audio pkt codec=$codec len=${plain.size}B")
                        }
                        if (aCount <= 5L) {
                            val headLen = minOf(12, plain.size)
                            val headHex = plain.copyOf(headLen).joinToString("") { "%02x".format(it) }
                            ConnectionTraceLog.info(
                                TraceTag.MEDIA,
                                "[AUDIO_DBG] $cameraName: pkt#=$aCount codec=$codec len=${plain.size} headHex=$headHex"
                            )
                        }
                        if (sessionGeneration.get() != myGen) return
                        onOpusAudioFrame(plain, ptsUs, codec)
                    }
                }
            }
        } catch (t: Throwable) {
            if (isGenerationActive(myGen)) {
                val msg = t.message ?: t.javaClass.simpleName
                ConnectionTraceLog.warn(TraceTag.MEDIA, "$cameraName: Stream stopped: $msg")
                handleSocketClosed("media loop: $msg", t, myGen)
            }
        }
    }

    /**
     * Exact port of `bridge.Session.Command(op, body, expected)`.
     */
    fun sendCommand(op: Int, bodyJson: String, expectedOp: Int = 0): Pair<Int, ByteArray>? {
        MissAllowlist.requireAllowed(op)
        val gen: Long
        val c: Cs2Connection
        val key: ByteArray
        lifecycleLock.withLock {
            gen = sessionGeneration.get()
            c = conn ?: throw IOException("Not connected")
            key = sessionKey
        }
        if (key.size != 32) throw IOException("Missing session key")

        ctrlLock.withLock {
            val future = if (expectedOp != 0) CompletableFuture<Pair<Int, ByteArray>>() else null
            if (future != null) {
                pendingReplyOp = expectedOp
                pendingReplyFuture = future
            }
            try {
                val sealed = MissWireCodec.sealCommandBody(op, bodyJson.toByteArray(Charsets.UTF_8), key)
                c.writeCommand(MissWireCodec.CMD_ENCRYPTED_WRAPPER, sealed)
                if (future != null) {
                    return future.get(4, TimeUnit.SECONDS)
                }
                return null
            } catch (t: Throwable) {
                if (isSocketClosedError(t)) {
                    handleSocketClosed("sendCommand 0x${op.toString(16)}: ${t.message}", t, gen)
                }
                throw t
            } finally {
                if (future != null) {
                    pendingReplyOp = 0
                    pendingReplyFuture = null
                }
            }
        }
    }

    private fun startVideo(quality: StreamQuality, force: Boolean = false) {
        if (!force && videoStartSentForQuality == quality) return
        // Reset timestamp discontinuity tracker on quality switch so expected PTS reset never trips IDR gate
        resetVideoTsFlag = true
        val body = String(MissWireCodec.buildVideoStartJson(quality.subtype), Charsets.UTF_8)
        val txStartMs = System.currentTimeMillis()
        ConnectionTraceLog.info(TraceTag.MISS, "$cameraName: TX 0x1001->0x102 video_start $body")
        try {
            sendCommand(MissCommands.CMD_VIDEO_START, body, expectedOp = 0)
            val elapsedMs = (System.currentTimeMillis() - txStartMs).coerceAtLeast(0L)
            videoStartSentForQuality = quality
            com.example.core.data.StartupPerfTracker.markCameraTx102(cameraName)
            ConnectionTraceLog.info(
                TraceTag.MISS,
                "$cameraName: TX 0x1001->0x102 video_start ACK/sent (${elapsedMs}ms)"
            )
        } catch (t: Throwable) {
            val elapsedMs = (System.currentTimeMillis() - txStartMs).coerceAtLeast(0L)
            ConnectionTraceLog.warn(
                TraceTag.MISS,
                "$cameraName: TX 0x1001->0x102 video_start failed (${elapsedMs}ms): ${t.message}"
            )
            throw t
        }
    }

    private fun emitStats(myGen: Long, state: ConnectionState, detail: String, error: String?) {
        if (sessionGeneration.get() != myGen) return
        val c = conn
        val wireRtt = c?.liveRttMs?.get() ?: 0
        if (wireRtt > 0) {
            liveLatencyMs = wireRtt
        }
        onStatsUpdate(
            MissMediaStats(
                connectionState = state,
                statusDetail = detail,
                cameraIp = activeCameraIp,
                latencyMs = liveLatencyMs,
                bytesReceived = bytesReceived.get(),
                ringBufferUsed = c?.highWatermark?.get()?.toInt() ?: 0,
                droppedPackets = c?.dropped?.get() ?: 0L,
                reorderedPackets = c?.reordered?.get() ?: 0L,
                receivedPackets = c?.received?.get() ?: 0L,
                lastError = error
            )
        )
    }

    companion object {
        const val CS2_DEFAULT_PORT = Cs2Connection.CS2_DEFAULT_PORT
    }
}
