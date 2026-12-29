package com.example.core.media

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.view.Surface
import com.example.core.data.datastore.DecoderMode
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.TraceTag
import com.example.core.stream.GateDecision
import com.example.core.stream.HevcAnnexBParser
import com.example.core.stream.IdrGateStateMachine
import com.example.core.stream.IdrQueueResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors

enum class DecoderStage(val stepNumber: Int, val label: String) {
    STAGE_1_CSD_GATE(1, "Gate on Annex-B VPS/SPS/PPS csd-0 + IDR"),
    STAGE_2_QTI_HW(2, "c2.qti.hevc.decoder (no KEY_LOW_LATENCY)"),
    STAGE_3_SW_FALLBACK(3, "c2.android.hevc.decoder (auto-fallback)")
}

data class DecoderLadderState(
    val stage: DecoderStage = DecoderStage.STAGE_1_CSD_GATE,
    val activeCodecName: String = "waiting-csd0",
    val isHwDecoder: Boolean = false,
    val csd0Ready: Boolean = false,
    val idrSeen: Boolean = false,
    val awaitingIdr: Boolean = true,
    val isRendering: Boolean = false,
    val liveFps: Float = 0f,
    val bitrateKbps: Float = 0f,
    val droppedFrames: Long = 0L,
    val droppedFirstIdrCount: Int = 0,
    val idrGatePFrameDrops: Long = 0L,
    val greenFrameCount: Int = 0,
    val firstFrameGreenPct: Float = -1f,
    val lastGreenPct: Float = -1f,
    val timeToFirstRenderedFrameMs: Long = 0L,
    val timeToFirstCleanFrameMs: Long = 0L,
    val codecExceptionCount: Int = 0,
    val streamGapCount: Int = 0,
    val lastIdrWaitMs: Long = 0L,
    val gopDurationSec: Float = 0f,
    val videoWidth: Int = 640,
    val videoHeight: Int = 360,
    val watchdogTripped: Boolean = false,
    val lastError: String? = null
)

/**
 * Pure JVM math helpers for sliding-window FPS, bitrate, and Annex-B validation
 * (tested directly via JUnit without Android MediaCodec).
 */
object HevcGateMath {
    fun computeSlidingFps(timestampsMs: ArrayDeque<Long>, nowMs: Long, windowMs: Long = 1000L): Float {
        while (timestampsMs.isNotEmpty() && nowMs - timestampsMs.first() > windowMs) {
            timestampsMs.removeFirst()
        }
        return (timestampsMs.size.toFloat() * (1000f / windowMs.toFloat())).coerceIn(0f, 120f)
    }

    fun computeSlidingBitrateKbps(
        samples: ArrayDeque<Pair<Long, Int>>,
        nowMs: Long,
        windowMs: Long = 3000L
    ): Float {
        while (samples.isNotEmpty() && nowMs - samples.first().first > windowMs) {
            samples.removeFirst()
        }
        if (samples.isEmpty()) return 0f
        var totalBytes = 0L
        for (sample in samples) {
            totalBytes += sample.second
        }
        if (totalBytes <= 0L) return 0f
        val actualSpanMs = if (samples.size >= 2) {
            (nowMs - samples.first().first).coerceIn(500L, windowMs)
        } else {
            windowMs.coerceAtLeast(500L)
        }
        return (totalBytes.toFloat() * 8f / 1024f) * (1000f / actualSpanMs.toFloat())
    }

    fun startsWithAnnexBStartCode(data: ByteArray): Boolean {
        if (data.size < 4) return false
        return data[0] == 0.toByte() && data[1] == 0.toByte() && (
            data[2] == 1.toByte() || (data[2] == 0.toByte() && data[3] == 1.toByte())
            )
    }

    /**
     * Ensures an Annex-B NAL unit starts with a strict 4-byte `00 00 00 01` start code.
     */
    fun to4ByteStartCode(nal: ByteArray): ByteArray {
        if (nal.size >= 4 && nal[0] == 0.toByte() && nal[1] == 0.toByte() && nal[2] == 0.toByte() && nal[3] == 1.toByte()) {
            return nal
        }
        if (nal.size >= 3 && nal[0] == 0.toByte() && nal[1] == 0.toByte() && nal[2] == 1.toByte()) {
            val out = ByteArray(nal.size + 1)
            out[0] = 0
            System.arraycopy(nal, 0, out, 1, nal.size)
            return out
        }
        val out = ByteArray(nal.size + 4)
        out[3] = 1
        System.arraycopy(nal, 0, out, 4, nal.size)
        return out
    }

    /**
     * Prepends inline `VPS + SPS + PPS` (all with 4-byte `00 00 00 01` Annex-B start codes)
     * in front of an IDR frame if any parameter set is missing from the frame itself.
     */
    fun ensureInlineVpsSpsPps(
        frame: ByteArray,
        vps: ByteArray?,
        sps: ByteArray?,
        pps: ByteArray?,
        hasVps: Boolean,
        hasSps: Boolean,
        hasPps: Boolean
    ): ByteArray {
        val normalizedFrame = if (frame.size >= 4 && frame[0] == 0.toByte() && frame[1] == 0.toByte() && frame[2] == 0.toByte() && frame[3] == 1.toByte()) {
            frame
        } else {
            to4ByteStartCode(frame)
        }
        if (hasVps && hasSps && hasPps) return normalizedFrame
        if (vps == null || sps == null || pps == null) return normalizedFrame

        val v4 = to4ByteStartCode(vps)
        val s4 = to4ByteStartCode(sps)
        val p4 = to4ByteStartCode(pps)
        val out = ByteArrayOutputStream(v4.size + s4.size + p4.size + normalizedFrame.size)
        if (!hasVps) out.write(v4)
        if (!hasSps) out.write(s4)
        if (!hasPps) out.write(p4)
        out.write(normalizedFrame)
        return out.toByteArray()
    }
}

/**
 * Single-threaded actor HEVC MediaCodec decoder ladder (one dedicated thread per camera).
 *
 * Guarantees:
 * - 100% of MediaCodec calls (`configure`, `start`, `dequeueInputBuffer`, `queueInputBuffer`,
 *   `dequeueOutputBuffer`, `releaseOutputBuffer`, `stop`, `release`) execute strictly on this
 *   camera's single decoder thread via a serialized [Channel].
 * - Interleaved output draining after every queued frame during GOP replay (capped to latest
 *   IDR + up to 20 most recent frames), breaking immediately if the codec/Surface becomes invalid.
 * - Preserves latest matching `csd-0` + IDR across portrait <-> landscape Surface detach/attach.
 * - Trips the 2-second black-frame watchdog ONLY when `surface.isValid == true` AND at least
 *   one valid IDR has actually been queued into the active codec.
 */
class HevcDecoderLadder(
    private val scope: CoroutineScope,
    private val label: String = "cam",
    private val onFirstFrameRendered: (() -> Unit)? = null,
    private val onTelemetry: ((DecoderLadderState) -> Unit)? = null
) {
    private val _state = MutableStateFlow(DecoderLadderState())
    val state: StateFlow<DecoderLadderState> = _state.asStateFlow()

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "hevc-dec-$label").apply { isDaemon = true }
    }
    private val decoderDispatcher = executor.asCoroutineDispatcher()
    private val commandChannel = Channel<DecoderCmd>(capacity = CONTROL_QUEUE_CAPACITY)
    private val frameQueueLock = Any()
    private val frameQueue = ArrayDeque<DecoderCmd.FeedFrame>()
    private val drainScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    // State exclusively owned & mutated by the single decoder actor thread:
    private var codec: MediaCodec? = null
    private var codecGeneration: Long = 0L
    private var currentSurface: Surface? = null
    private var currentWidth: Int = 640
    private var currentHeight: Int = 360
    private var expectedWidth: Int? = null
    private var expectedHeight: Int? = null
    private var watchdogJob: Job? = null
    private var qualityVerifyJob: Job? = null
    private var qualitySwitchStartMs: Long = 0L
    private var qualitySwitchLabel: String? = null
    private var qualitySwitchVerified = false
    @Volatile var isAppResumed: Boolean = true
    @Volatile var isSurfaceCurrentlyVisible: Boolean = true
    @Volatile private var isSwitchingQuality: Boolean = false

    private val gateSm = IdrGateStateMachine()
    private var greenProbeJob: Job? = null
    @Volatile
    var greenFrameSampler: (() -> Float?)? = null
    @Volatile
    var onCodecSelected: ((String) -> Unit)? = null
    private var streamStartOrSwitchMs: Long = System.currentTimeMillis()
    private var firstFrameRenderedMs: Long = 0L
    private var firstCleanFrameMs: Long = 0L
    private var firstFrameGreenPct: Float = -1f
    private var lastGreenPct: Float = -1f

    private var vpsNal: ByteArray? = null
    private var spsNal: ByteArray? = null
    private var ppsNal: ByteArray? = null
    private var spsDims: HevcSpsParser.SpsDimensions? = null
    private var cachedCsd0: ByteArray? = null
    private val pendingGopFrames = ArrayDeque<PendingFrame>()
    private var hasSeenIdr = false
    private var hasQueuedIdrIntoActiveCodec = false
    private var hasRenderedFirstFrame = false
    private var loggedCsd0 = false
    private var loggedIdr = false
    private var loggedWaitingSurface = false
    private var loggedSpsMismatch = false
    private var loggedIdrGateDrop = false
    private val renderedFrameTimestampsMs = ArrayDeque<Long>()
    private val bitrateSamples = ArrayDeque<Pair<Long, Int>>()
    private var droppedFramesCount = 0L
    private var greenGuardDropCount = 0L
    private var codecExceptionCount = 0
    private var idrWaitStartMs = System.currentTimeMillis()
    private var lastIdrWaitMs = 0L
    private var lastIdrArrivalMs = 0L
    private var lastGopDurationSec = 0f
    private var lastTelemetryEmitMs = 0L
    private var decoderMode: DecoderMode = DecoderMode.AUTO_HW_TO_SW

    // Scoped per resolution (e.g. "2304x1296") so 360p stays on HW even if 2K falls back to SW
    @Volatile
    private var swFallbackResolutionsSnapshot: Set<String> = emptySet()
    private val swFallbackResolutions = mutableSetOf<String>()

    private data class PendingFrame(val data: ByteArray, val ptsUs: Long, val isIdr: Boolean)
    internal data class HeaderExtractResult(
        val frameSpsDims: HevcSpsParser.SpsDimensions?,
        val hasIncompatibleSps: Boolean
    )

    private sealed class DecoderCmd {
        data class SetDecoderMode(val mode: DecoderMode) : DecoderCmd()
        data class PrepareQualitySwitch(val width: Int, val height: Int, val qualityLabel: String) : DecoderCmd()
        data class AttachSurface(val surface: Surface, val width: Int, val height: Int) : DecoderCmd()
        data class DetachSurface(val expectedSurface: Surface?) : DecoderCmd()
        data class NotifyStreamGap(val reason: String) : DecoderCmd()
        data class FeedFrame(val data: ByteArray, val ptsUs: Long, val isIdr: Boolean) : DecoderCmd()
        data object DrainFrames : DecoderCmd()
        data class StartOnSurface(val surface: Surface?, val width: Int, val height: Int, val csd0: ByteArray?) : DecoderCmd()
        data class WatchdogTick(val generation: Long) : DecoderCmd()
        data class QualityVerifyTimeout(val generationLabel: String, val width: Int, val height: Int) : DecoderCmd()
        data class GreenSampleResult(val generation: Long, val greenPct: Float, val isInitial: Boolean) : DecoderCmd()
        data object ClearPendingSwitch : DecoderCmd()
        data object ForceRecreate : DecoderCmd()
        data object Release : DecoderCmd()
    }

    init {
        scope.launch(decoderDispatcher) {
            for (cmd in commandChannel) {
                try {
                    handleCommand(cmd)
                } catch (t: Throwable) {
                    ConnectionTraceLog.error(TraceTag.CODEC, "$label: actor error on ${cmd.javaClass.simpleName}", t)
                }
            }
        }
    }

    // ---- Public non-blocking API (never touches MediaCodec directly) ----

    fun setDecoderMode(mode: DecoderMode) {
        commandChannel.trySend(DecoderCmd.SetDecoderMode(mode))
    }

    fun prepareForQualitySwitch(width: Int, height: Int, qualityLabel: String) {
        commandChannel.trySend(DecoderCmd.PrepareQualitySwitch(width, height, qualityLabel))
    }

    fun bindSurface(surface: Surface?, width: Int, height: Int) {
        if (surface == null || !surface.isValid) {
            commandChannel.trySend(DecoderCmd.DetachSurface(expectedSurface = null))
        } else {
            commandChannel.trySend(DecoderCmd.AttachSurface(surface, width, height))
        }
    }

    /**
     * Identity-checked detach so an offscreen pager page destroying its old Surface
     * can NEVER detach a newly active Surface bound to this camera.
     */
    fun detachSurface(expectedSurface: Surface? = null) {
        commandChannel.trySend(DecoderCmd.DetachSurface(expectedSurface = expectedSurface))
    }

    fun notifyStreamGap(reason: String) {
        commandChannel.trySend(DecoderCmd.NotifyStreamGap(reason))
    }

    fun feedAnnexBFrame(frame: ByteArray, ptsUs: Long) {
        if (frame.isEmpty()) return
        if (!HevcAnnexBParser.startsWithStartCode(frame)) {
            notifyStreamGap("invalid Annex-B start code (${frame.size}B)")
            return
        }
        val isIrap = HevcAnnexBParser.containsIrap(frame)
        val cmd = DecoderCmd.FeedFrame(frame, ptsUs, isIrap)
        synchronized(frameQueueLock) {
            if (frameQueue.size >= MAX_FRAME_QUEUE_CAPACITY) {
                val dropIdx = frameQueue.indexOfFirst { !it.isIdr }
                if (dropIdx >= 0) {
                    frameQueue.removeAt(dropIdx)
                } else {
                    frameQueue.removeFirst()
                }
                droppedFramesCount++
            }
            frameQueue.addLast(cmd)
        }
        if (drainScheduled.compareAndSet(false, true)) {
            if (commandChannel.trySend(DecoderCmd.DrainFrames).isFailure) {
                drainScheduled.set(false)
            }
        }
    }

    private fun clearQueuedFrames() {
        synchronized(frameQueueLock) {
            frameQueue.clear()
        }
    }

    fun startOnSurface(surface: Surface?, width: Int, height: Int, csd0: ByteArray?) {
        commandChannel.trySend(DecoderCmd.StartOnSurface(surface, width, height, csd0))
    }

    fun forceRecreate() {
        commandChannel.trySend(DecoderCmd.ForceRecreate)
    }

    fun clearPendingQualitySwitch() {
        isSwitchingQuality = false
        commandChannel.trySend(DecoderCmd.ClearPendingSwitch)
    }

    fun releaseDeterministic() {
        commandChannel.trySend(DecoderCmd.Release)
    }

    fun close() {
        commandChannel.trySend(DecoderCmd.Release)
        commandChannel.close()
        runCatching { executor.shutdown() }
    }

    fun isResolutionOnSwFallback(width: Int, height: Int): Boolean =
        resolutionKey(width, height) in swFallbackResolutionsSnapshot

    // ---- Single-Threaded Actor Implementation ----

    private fun handleCommand(cmd: DecoderCmd) {
        when (cmd) {
            is DecoderCmd.SetDecoderMode -> handleSetDecoderMode(cmd.mode)
            is DecoderCmd.PrepareQualitySwitch -> handlePrepareQualitySwitch(cmd.width, cmd.height, cmd.qualityLabel)
            is DecoderCmd.AttachSurface -> handleAttachSurface(cmd.surface, cmd.width, cmd.height)
            is DecoderCmd.DetachSurface -> handleDetachSurface(cmd.expectedSurface)
            is DecoderCmd.NotifyStreamGap -> handleNotifyStreamGap(cmd.reason)
            is DecoderCmd.FeedFrame -> handleFeedFrame(cmd.data, cmd.ptsUs, cmd.isIdr)
            is DecoderCmd.DrainFrames -> {
                val next: DecoderCmd.FeedFrame?
                val hasMore: Boolean
                synchronized(frameQueueLock) {
                    next = if (frameQueue.isNotEmpty()) frameQueue.removeFirst() else null
                    hasMore = frameQueue.isNotEmpty()
                }
                if (next != null) {
                    handleFeedFrame(next.data, next.ptsUs, next.isIdr)
                }
                if (hasMore) {
                    if (commandChannel.trySend(DecoderCmd.DrainFrames).isFailure) {
                        drainScheduled.set(false)
                    }
                } else {
                    drainScheduled.set(false)
                    val recheck = synchronized(frameQueueLock) { frameQueue.isNotEmpty() }
                    if (recheck && drainScheduled.compareAndSet(false, true)) {
                        if (commandChannel.trySend(DecoderCmd.DrainFrames).isFailure) {
                            drainScheduled.set(false)
                        }
                    }
                }
            }
            is DecoderCmd.StartOnSurface -> handleStartOnSurface(cmd.surface, cmd.width, cmd.height, cmd.csd0)
            is DecoderCmd.WatchdogTick -> handleWatchdogTick(cmd.generation)
            is DecoderCmd.QualityVerifyTimeout -> handleQualityVerifyTimeout(cmd.generationLabel, cmd.width, cmd.height)
            is DecoderCmd.GreenSampleResult -> handleGreenSampleResult(cmd.generation, cmd.greenPct, cmd.isInitial)
            is DecoderCmd.ForceRecreate -> {
                val s = currentSurface
                val c = cachedCsd0
                releaseCodecInternal()
                streamStartOrSwitchMs = System.currentTimeMillis()
                firstFrameRenderedMs = 0L
                firstCleanFrameMs = 0L
                firstFrameGreenPct = -1f
                if (s != null && s.isValid && c != null && hasSeenIdr && isSpsMatchingExpected()) {
                    val cfgW = spsDims?.width ?: currentWidth
                    val cfgH = spsDims?.height ?: currentHeight
                    if (tryStartCodecInternal(s, cfgW, cfgH, c)) {
                        replayPendingGopInternal()
                    }
                }
            }
            is DecoderCmd.ClearPendingSwitch -> {
                qualityVerifyJob?.cancel()
                qualityVerifyJob = null
                qualitySwitchLabel = null
                qualitySwitchStartMs = 0L
                qualitySwitchVerified = true
                isSwitchingQuality = false
            }
            is DecoderCmd.Release -> {
                qualityVerifyJob?.cancel()
                qualityVerifyJob = null
                qualitySwitchLabel = null
                qualitySwitchStartMs = 0L
                qualitySwitchVerified = true
                isSwitchingQuality = false
                greenProbeJob?.cancel()
                greenProbeJob = null
                clearQueuedFrames()
                releaseCodecInternal()
            }
        }
    }

    private fun handleNotifyStreamGap(reason: String) {
        gateSm.onStreamGap()
        loggedIdrGateDrop = false
        idrWaitStartMs = System.currentTimeMillis()
        pendingGopFrames.clear()
        clearQueuedFrames()
        // Recreate cleanly on decoder thread instead of flush() so Qualcomm reference buffers never go green
        releaseCodecInternal()
        ConnectionTraceLog.warn(TraceTag.CODEC, "$label: stream gap ($reason) -> recreated decoder & strict IDR gate active")
        publishTelemetryCopy()
    }

    private fun handlePrepareQualitySwitch(width: Int, height: Int, qualityLabel: String) {
        clearQueuedFrames()
        releaseCodecInternal()
        greenProbeJob?.cancel()
        greenProbeJob = null
        expectedWidth = width
        expectedHeight = height
        currentWidth = width
        currentHeight = height
        gateSm.onQualitySwitchRequested(width, height)
        streamStartOrSwitchMs = System.currentTimeMillis()
        firstFrameRenderedMs = 0L
        firstCleanFrameMs = 0L
        firstFrameGreenPct = -1f
        lastGreenPct = -1f
        vpsNal = null
        spsNal = null
        ppsNal = null
        spsDims = null
        cachedCsd0 = null
        pendingGopFrames.clear()
        renderedFrameTimestampsMs.clear()
        bitrateSamples.clear()
        hasSeenIdr = false
        hasQueuedIdrIntoActiveCodec = false
        hasRenderedFirstFrame = false
        loggedCsd0 = false
        loggedIdr = false
        loggedWaitingSurface = false
        loggedSpsMismatch = false
        loggedIdrGateDrop = false
        idrWaitStartMs = streamStartOrSwitchMs
        qualitySwitchStartMs = idrWaitStartMs
        qualitySwitchLabel = qualityLabel
        qualitySwitchVerified = false
        isSwitchingQuality = true
        qualityVerifyJob?.cancel()
        qualityVerifyJob = scope.launch(Dispatchers.Default) {
            delay(QUALITY_VERIFY_TIMEOUT_MS)
            commandChannel.trySend(DecoderCmd.QualityVerifyTimeout(qualityLabel, width, height))
        }
        updateState(
            DecoderLadderState(
                stage = DecoderStage.STAGE_1_CSD_GATE,
                activeCodecName = "waiting-$qualityLabel",
                isHwDecoder = false,
                csd0Ready = false,
                idrSeen = false,
                awaitingIdr = true,
                isRendering = false,
                liveFps = 0f,
                bitrateKbps = 0f,
                droppedFrames = droppedFramesCount,
                droppedFirstIdrCount = gateSm.droppedFirstIdrCount,
                idrGatePFrameDrops = greenGuardDropCount,
                greenFrameCount = gateSm.greenFrameCount,
                firstFrameGreenPct = -1f,
                lastGreenPct = -1f,
                timeToFirstRenderedFrameMs = 0L,
                timeToFirstCleanFrameMs = 0L,
                codecExceptionCount = codecExceptionCount,
                streamGapCount = gateSm.streamGapCount,
                lastIdrWaitMs = lastIdrWaitMs,
                gopDurationSec = lastGopDurationSec,
                watchdogTripped = resolutionKey(width, height) in swFallbackResolutions,
                lastError = null
            )
        )
        ConnectionTraceLog.info(TraceTag.CODEC, "$label: flushed csd-0 & released decoder for $qualityLabel (${width}x$height)")
    }

    private fun handleSetDecoderMode(mode: DecoderMode) {
        if (decoderMode == mode) return
        decoderMode = mode
        ConnectionTraceLog.info(TraceTag.CODEC, "$label: decoder mode -> ${mode.label}")
        val s = currentSurface
        val csd0 = cachedCsd0
        releaseCodecInternal()
        if (s != null && s.isValid && csd0 != null && hasSeenIdr && isSpsMatchingExpected()) {
            val cfgW = spsDims?.width ?: currentWidth
            val cfgH = spsDims?.height ?: currentHeight
            if (tryStartCodecInternal(s, cfgW, cfgH, csd0)) {
                replayPendingGopInternal()
            }
        }
    }

    private fun handleDetachSurface(expectedSurface: Surface?) {
        // Identity guard: never let a stale/offscreen Surface teardown kill a newer active Surface
        if (expectedSurface != null && currentSurface != null && currentSurface !== expectedSurface) {
            return
        }
        // Release MediaCodec cleanly on the decoder thread while PRESERVING csd-0 + latest IDR/GOP
        // so portrait <-> landscape rotation immediately replays into the new Surface.
        currentSurface = null
        clearQueuedFrames()
        releaseCodecInternal()
        loggedWaitingSurface = false
        gateSm.onSurfaceRecreated()
    }

    private fun handleAttachSurface(surface: Surface, width: Int, height: Int) {
        if (!surface.isValid) {
            handleDetachSurface(surface)
            return
        }
        val previous = currentSurface
        val isNewSurface = previous !== surface
        currentSurface = surface
        if (isNewSurface) {
            releaseCodecInternal()
        }
        if (expectedWidth == null && width > 0) currentWidth = width
        if (expectedHeight == null && height > 0) currentHeight = height
        loggedWaitingSurface = false
        if (isNewSurface) {
            gateSm.onSurfaceRecreated()
            streamStartOrSwitchMs = System.currentTimeMillis()
            firstFrameRenderedMs = 0L
            firstCleanFrameMs = 0L
            firstFrameGreenPct = -1f
            idrWaitStartMs = streamStartOrSwitchMs
        }

        val csd0 = cachedCsd0
        val hasLeadingIdr = pendingGopFrames.firstOrNull()?.isIdr == true
        val dims = spsDims
        val dimsMatch = dims != null && isSpsMatchingExpected() &&
            (expectedWidth == null || (dims.width == expectedWidth && dims.height == expectedHeight))
        if (csd0 != null && hasSeenIdr && hasLeadingIdr && codec == null && dimsMatch) {
            val cfgW = dims.width
            val cfgH = dims.height
            if (tryStartCodecInternal(surface, cfgW, cfgH, csd0)) {
                val count = pendingGopFrames.size
                if (count > 0) {
                    ConnectionTraceLog.info(
                        TraceTag.CODEC,
                        "$label: surface valid -> immediately replaying $count held GOP frame(s) (${cfgW}x$cfgH)"
                    )
                }
                replayPendingGopInternal()
            }
        }
    }

    private fun handleFeedFrame(frame: ByteArray, ptsUs: Long, isIdr: Boolean) {
        val now = System.currentTimeMillis()
        val extractRes = extractAndCacheHeaders(frame)
        if (extractRes.hasIncompatibleSps) {
            droppedFramesCount++
            greenGuardDropCount++
            return
        }
        bitrateSamples.addLast(now to frame.size)
        val frameDims = extractRes.frameSpsDims
        val existingCodec = codec
        if (existingCodec != null && frameDims != null &&
            (frameDims.width != currentWidth || frameDims.height != currentHeight)
        ) {
            val expW = expectedWidth
            val expH = expectedHeight
            if (expW != null && expH != null) {
                droppedFramesCount++
                greenGuardDropCount++
                if (!loggedSpsMismatch) {
                    loggedSpsMismatch = true
                    ConnectionTraceLog.info(
                        TraceTag.CODEC,
                        "$label: dropping ${frameDims.width}x${frameDims.height} frame while active codec expects ${expW}x$expH"
                    )
                }
                return
            } else {
                ConnectionTraceLog.info(
                    TraceTag.CODEC,
                    "$label: resolution change ${currentWidth}x$currentHeight -> ${frameDims.width}x${frameDims.height}; recreating decoder"
                )
                releaseCodecInternal()
                pendingGopFrames.clear()
                currentWidth = frameDims.width
                currentHeight = frameDims.height
            }
        }
        val dims = frameDims ?: spsDims
        val matchesExpected = isSpsMatchingExpected()
        val hasCompleteCsd0 = vpsNal != null && spsNal != null && ppsNal != null && cachedCsd0 != null

        if (isIdr) {
            if (matchesExpected && hasCompleteCsd0) {
                if (lastIdrArrivalMs > 0L) {
                    val deltaSec = (now - lastIdrArrivalMs) / 1000f
                    if (deltaSec in 0.2f..30f) {
                        lastGopDurationSec = deltaSec
                    }
                }
                lastIdrArrivalMs = now
                if (!loggedIdr) {
                    loggedIdr = true
                    ConnectionTraceLog.ok(
                        TraceTag.CODEC,
                        "$label: IDR frame received (${frame.size}B${dims?.let { " ${it.width}x${it.height}" }.orEmpty()})"
                    )
                }
                hasSeenIdr = true
                // Always keep the latest IDR + recent frames in memory so rotation can replay instantly
                pendingGopFrames.clear()
                pendingGopFrames.addLast(PendingFrame(frame.copyOf(), ptsUs, true))
            } else if (!loggedSpsMismatch && dims != null) {
                loggedSpsMismatch = true
                ConnectionTraceLog.info(
                    TraceTag.CODEC,
                    "$label: ignoring stale ${dims.width}x${dims.height} IDR while awaiting ${expectedWidth}x$expectedHeight"
                )
            } else if (!hasCompleteCsd0) {
                droppedFramesCount++
                greenGuardDropCount++
            }
        } else if (hasSeenIdr && matchesExpected && pendingGopFrames.isNotEmpty()) {
            if (pendingGopFrames.size < MAX_PENDING_GOP_FRAMES) {
                pendingGopFrames.addLast(PendingFrame(frame.copyOf(), ptsUs, false))
            }
        }

        val csd0 = cachedCsd0
        val surface = currentSurface
        var replayedCurrentFrame = false
        if (hasCompleteCsd0 && csd0 != null && hasSeenIdr && matchesExpected && codec == null && pendingGopFrames.firstOrNull()?.isIdr == true) {
            if (surface == null || !surface.isValid) {
                if (!loggedWaitingSurface) {
                    loggedWaitingSurface = true
                    ConnectionTraceLog.info(TraceTag.CODEC, "$label: holding GOP keyframe until Surface is valid")
                }
            } else {
                val cfgW = dims?.width ?: currentWidth
                val cfgH = dims?.height ?: currentHeight
                if (tryStartCodecInternal(surface, cfgW, cfgH, csd0)) {
                    val tailPts = pendingGopFrames.lastOrNull()?.ptsUs
                    val tailSize = pendingGopFrames.lastOrNull()?.data?.size
                    replayPendingGopInternal()
                    replayedCurrentFrame = (tailPts == ptsUs && tailSize == frame.size)
                }
            }
        }

        val active = codec
        if (active == null) {
            if (!isIdr) {
                droppedFramesCount++
                greenGuardDropCount++
            }
            updateState(
                _state.value.copy(
                    stage = DecoderStage.STAGE_1_CSD_GATE,
                    csd0Ready = hasCompleteCsd0,
                    idrSeen = hasSeenIdr,
                    awaitingIdr = gateSm.awaitingIdr,
                    bitrateKbps = HevcGateMath.computeSlidingBitrateKbps(bitrateSamples, now),
                    droppedFrames = droppedFramesCount,
                    droppedFirstIdrCount = gateSm.droppedFirstIdrCount,
                    idrGatePFrameDrops = greenGuardDropCount,
                    greenFrameCount = gateSm.greenFrameCount,
                    streamGapCount = gateSm.streamGapCount,
                    gopDurationSec = lastGopDurationSec
                )
            )
            return
        }

        if (!replayedCurrentFrame) {
            val decision = gateSm.evaluateFrame(
                isIrap = isIdr,
                hasCompleteCsd0 = hasCompleteCsd0,
                frameWidth = dims?.width,
                frameHeight = dims?.height,
                ptsUs = ptsUs
            )
            if (decision != GateDecision.ACCEPT) {
                droppedFramesCount++
                greenGuardDropCount++
                if (!loggedIdrGateDrop && decision == GateDecision.DROP_AWAITING_IDR) {
                    loggedIdrGateDrop = true
                    ConnectionTraceLog.info(
                        TraceTag.CODEC,
                        "$label: strict IDR gate dropping P/B frames until next IRAP (decision=${decision.name} awaitingIdr=${gateSm.awaitingIdr})"
                    )
                }
                publishTelemetryCopy(now)
                return
            }
            queueFrameAndDrainInternal(active, frame, ptsUs, isIdr)
        }
    }

    private fun replayPendingGopInternal() {
        val frames = pendingGopFrames.toList()
        if (frames.isEmpty()) return
        val startIdx = frames.indexOfLast { it.isIdr }
        if (startIdx < 0) {
            // Refuse to replay a headless GOP that would trigger green-screen corruption
            pendingGopFrames.clear()
            gateSm.onSurfaceRecreated()
            return
        }
        for (idx in startIdx until frames.size) {
            val pf = frames[idx]
            val active = codec ?: break
            val surf = currentSurface
            if (surf == null || !surf.isValid) break
            // Interleaved output draining after EVERY queued frame prevents buffer starvation/deadlock
            val ok = queueFrameAndDrainInternal(active, pf.data, pf.ptsUs, pf.isIdr)
            if (!ok) break
        }
    }

    private fun queueFrameAndDrainInternal(
        activeCodec: MediaCodec,
        frame: ByteArray,
        ptsUs: Long,
        isIdr: Boolean
    ): Boolean {
        if (codec !== activeCodec || currentSurface?.isValid != true) return false
        if (gateSm.awaitingIdr && !isIdr) {
            droppedFramesCount++
            greenGuardDropCount++
            return false
        }
        return try {
            // Prepend inline 4-byte VPS+SPS+PPS on every IRAP/IDR when csd-0 is configured in MediaFormat
            // (do NOT mix BUFFER_FLAG_CODEC_CONFIG into the same buffer or queue a separate competing config buffer)
            val frameToQueue = if (isIdr) {
                HevcAnnexBParser.prependInlineParamSetsIfMissing(
                    frame = frame,
                    vps = vpsNal,
                    sps = spsNal,
                    pps = ppsNal
                )
            } else {
                frame
            }

            val parsedAu = if (isIdr) HevcAnnexBParser.parseAccessUnit(frameToQueue) else null
            val maxRetries = if (isIdr && gateSm.awaitingIdr) 5 else 1
            var inIdx = -1
            for (attempt in 0 until maxRetries) {
                inIdx = activeCodec.dequeueInputBuffer(INPUT_DEQUEUE_TIMEOUT_US)
                if (inIdx >= 0) break
            }

            var bufCap = 0
            val flags = if (isIdr) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            val queueResult: IdrQueueResult = if (inIdx < 0) {
                droppedFramesCount++
                IdrQueueResult.DROPPED_NO_BUF
            } else {
                val inputBuf = activeCodec.getInputBuffer(inIdx)
                if (inputBuf == null) {
                    IdrQueueResult.DROPPED_NO_BUF
                } else {
                    inputBuf.clear()
                    bufCap = inputBuf.remaining()
                    if (frameToQueue.size > bufCap) {
                        // Never truncate an HEVC frame — release slot unused with 0 length? Better: keep gate closed & return TOO_BIG
                        runCatching { activeCodec.queueInputBuffer(inIdx, 0, 0, ptsUs, 0) }
                        droppedFramesCount++
                        greenGuardDropCount++
                        IdrQueueResult.TOO_BIG
                    } else {
                        inputBuf.put(frameToQueue, 0, frameToQueue.size)
                        activeCodec.queueInputBuffer(inIdx, 0, frameToQueue.size, ptsUs, flags)
                        IdrQueueResult.OK
                    }
                }
            }

            gateSm.onQueueAttemptResult(isIrap = isIdr, result = queueResult, ptsUs = ptsUs)

            if (isIdr) {
                val nalList = parsedAu?.nalTypes?.joinToString(",") ?: "?"
                val scLen = parsedAu?.dominantStartCodeLen ?: 0
                val greenLabel = if (firstFrameGreenPct >= 0f) "%.1f%%".format(firstFrameGreenPct) else "pending"
                val line = "$label: IDR_QUEUE decoder=${_state.value.activeCodecName} res=${currentWidth}x$currentHeight " +
                    "len=${frameToQueue.size}B bufCap=${bufCap}B nals=[$nalList] sc=$scLen flags=$flags " +
                    "result=${queueResult.name} firstGreenPct=$greenLabel"
                if (queueResult == IdrQueueResult.OK) {
                    com.example.core.data.StartupPerfTracker.markCameraFirstIdr(label)
                    ConnectionTraceLog.ok(TraceTag.CODEC, line)
                    lastIdrWaitMs = (System.currentTimeMillis() - idrWaitStartMs).coerceAtLeast(0L)
                    loggedIdrGateDrop = false
                    if (!hasQueuedIdrIntoActiveCodec) {
                        hasQueuedIdrIntoActiveCodec = true
                        armWatchdogIfNeededInternal()
                    }
                } else {
                    ConnectionTraceLog.warn(TraceTag.CODEC, line)
                }
            }

            if (queueResult == IdrQueueResult.OK && codec === activeCodec && currentSurface?.isValid == true) {
                drainOutputBuffersInternal(activeCodec)
                true
            } else {
                false
            }
        } catch (ce: MediaCodec.CodecException) {
            codecExceptionCount++
            gateSm.onSurfaceRecreated()
            ConnectionTraceLog.error(
                TraceTag.CODEC,
                "$label: CodecException code=${ce.errorCode} recoverable=${ce.isRecoverable} (${_state.value.activeCodecName})",
                ce
            )
            handleCodecFailureInternal("CodecException(${ce.errorCode}): ${ce.diagnosticInfo}", isRealCodecError = true)
            false
        } catch (iae: IllegalArgumentException) {
            gateSm.onSurfaceRecreated()
            if (currentSurface?.isValid != true) {
                ConnectionTraceLog.info(TraceTag.CODEC, "$label: surface detached during decode; releasing cleanly")
            } else {
                ConnectionTraceLog.warn(TraceTag.CODEC, "$label: transient IllegalArgumentException on valid surface: ${iae.message}")
            }
            releaseCodecInternal()
            false
        } catch (ise: IllegalStateException) {
            gateSm.onSurfaceRecreated()
            ConnectionTraceLog.info(TraceTag.CODEC, "$label: codec state changed (${ise.message}); releasing")
            releaseCodecInternal()
            false
        } catch (t: Throwable) {
            gateSm.onSurfaceRecreated()
            ConnectionTraceLog.error(TraceTag.CODEC, "$label: decode error", t)
            handleCodecFailureInternal(t.message ?: t.javaClass.simpleName, isRealCodecError = false)
            false
        }
    }

    private fun drainOutputBuffersInternal(activeCodec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var drained = 0
        while (drained < 16 && codec === activeCodec && currentSurface?.isValid == true) {
            val outIdx = activeCodec.dequeueOutputBuffer(info, 0L)
            if (outIdx < 0) break
            activeCodec.releaseOutputBuffer(outIdx, true)
            onFrameRenderedInternal()
            drained++
        }
    }

    private fun handleCodecFailureInternal(reason: String, isRealCodecError: Boolean) {
        val wasHw = _state.value.isHwDecoder
        val s = currentSurface
        val surfaceValid = s != null && s.isValid
        val dims = spsDims
        val resW = dims?.width ?: currentWidth
        val resH = dims?.height ?: currentHeight
        val resKey = resolutionKey(resW, resH)
        releaseCodecInternal()
        if (isRealCodecError && surfaceValid && wasHw && resKey !in swFallbackResolutions) {
            markSwFallback(resKey)
            ConnectionTraceLog.warn(TraceTag.CODEC, "$label: falling back HW -> $SW_HEVC_DECODER for $resKey ($reason)")
            val csd0 = cachedCsd0
            if (s != null && csd0 != null) {
                val started = configureAndStartInternal(
                    SW_HEVC_DECODER,
                    s,
                    resW,
                    resH,
                    csd0,
                    DecoderStage.STAGE_3_SW_FALLBACK,
                    reason
                ).started
                if (started) {
                    replayPendingGopInternal()
                }
            }
        } else {
            updateState(_state.value.copy(lastError = reason, isRendering = false))
        }
    }

    private fun handleStartOnSurface(surface: Surface?, width: Int, height: Int, csd0: ByteArray?) {
        currentSurface = surface
        currentWidth = width
        currentHeight = height
        releaseCodecInternal()
        if (surface == null || !surface.isValid || csd0 == null || !hasRequiredAnnexBHeaders(csd0)) {
            updateState(
                DecoderLadderState(
                    stage = DecoderStage.STAGE_1_CSD_GATE,
                    activeCodecName = "waiting-csd0",
                    csd0Ready = csd0 != null,
                    idrSeen = hasSeenIdr
                )
            )
            return
        }
        cachedCsd0 = csd0
        hasSeenIdr = true
        tryStartCodecInternal(surface, width, height, csd0)
    }

    private fun tryStartCodecInternal(surface: Surface, width: Int, height: Int, csd0: ByteArray): Boolean {
        if (!surface.isValid) {
            if (!loggedWaitingSurface) {
                loggedWaitingSurface = true
                ConnectionTraceLog.info(TraceTag.CODEC, "$label: skipped configure — Surface invalid")
            }
            return false
        }
        releaseCodecInternal()

        val resKey = resolutionKey(width, height)
        val forceSw = decoderMode == DecoderMode.FORCE_SW
        val qtiAvailable = !forceSw && resKey !in swFallbackResolutions && hasCodec(QTI_HEVC_DECODER)
        val initialCodec = if (qtiAvailable) QTI_HEVC_DECODER else SW_HEVC_DECODER
        val initialStage = if (qtiAvailable) DecoderStage.STAGE_2_QTI_HW else DecoderStage.STAGE_3_SW_FALLBACK

        val result = configureAndStartInternal(initialCodec, surface, width, height, csd0, initialStage, null)
        if (!result.started) {
            if (qtiAvailable && result.shouldFallbackToSw && surface.isValid) {
                markSwFallback(resKey)
                val swResult = configureAndStartInternal(
                    SW_HEVC_DECODER,
                    surface,
                    width,
                    height,
                    csd0,
                    DecoderStage.STAGE_3_SW_FALLBACK,
                    "HW init failed"
                )
                return swResult.started
            }
            return false
        }
        hasRenderedFirstFrame = false
        hasQueuedIdrIntoActiveCodec = false
        return true
    }

    private fun armWatchdogIfNeededInternal() {
        val activeState = _state.value
        val s = currentSurface
        if (!activeState.isHwDecoder ||
            hasRenderedFirstFrame ||
            !hasQueuedIdrIntoActiveCodec ||
            s == null ||
            !s.isValid ||
            !isSurfaceCurrentlyVisible ||
            !isAppResumed ||
            isSwitchingQuality
        ) {
            return
        }
        val gen = codecGeneration
        watchdogJob?.cancel()
        watchdogJob = scope.launch(Dispatchers.Default) {
            delay(BLACK_FRAME_WATCHDOG_MS)
            commandChannel.trySend(DecoderCmd.WatchdogTick(gen))
        }
    }

    private fun handleWatchdogTick(generation: Long) {
        if (generation != codecGeneration) return
        if (!isSurfaceCurrentlyVisible || !isAppResumed || isSwitchingQuality) {
            return
        }
        val s = currentSurface
        val c = cachedCsd0
        if (!hasRenderedFirstFrame && hasQueuedIdrIntoActiveCodec && s != null && s.isValid && c != null && codec != null) {
            val dims = spsDims
            val resW = dims?.width ?: currentWidth
            val resH = dims?.height ?: currentHeight
            val key = resolutionKey(resW, resH)
            ConnectionTraceLog.warn(TraceTag.CODEC, "$label: 3.5s black-frame watchdog tripped on $QTI_HEVC_DECODER ($key) -> SW fallback")
            markSwFallback(key)
            releaseCodecInternal()
            val started = configureAndStartInternal(
                SW_HEVC_DECODER,
                s,
                resW,
                resH,
                c,
                DecoderStage.STAGE_3_SW_FALLBACK,
                "3.5s black-frame watchdog"
            ).started
            if (started) {
                replayPendingGopInternal()
            }
        }
    }

    private fun handleQualityVerifyTimeout(expectedLabel: String, width: Int, height: Int) {
        if (!qualitySwitchVerified && qualitySwitchLabel == expectedLabel) {
            val elapsed = (System.currentTimeMillis() - qualitySwitchStartMs).coerceAtLeast(1L)
            qualitySwitchVerified = true
            isSwitchingQuality = false
            ConnectionTraceLog.verifyTimeout(
                label,
                "Switch to $expectedLabel",
                "awaiting ${width}x$height SPS + first frame",
                elapsed
            )
            armWatchdogIfNeededInternal()
        }
    }

    private data class ConfigureOutcome(val started: Boolean, val shouldFallbackToSw: Boolean)

    private fun configureAndStartInternal(
        codecName: String,
        surface: Surface,
        width: Int,
        height: Int,
        csd0: ByteArray,
        stage: DecoderStage,
        reason: String?
    ): ConfigureOutcome {
        if (!surface.isValid) {
            return ConfigureOutcome(started = false, shouldFallbackToSw = false)
        }
        var created: MediaCodec? = null
        return try {
            val maxInputBytes = if (width >= 1920 || height >= 1080) MAX_INPUT_SIZE_2K else MAX_INPUT_SIZE_360P
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputBytes)
                // Intentionally do NOT set KEY_LOW_LATENCY for c2.qti.hevc.decoder stability on SD 778G
            }
            created = MediaCodec.createByCodecName(codecName)
            created.configure(format, surface, null, 0)
            created.start()
            codec = created
            codecGeneration++
            currentWidth = width
            currentHeight = height
            hasQueuedIdrIntoActiveCodec = false
            gateSm.onSurfaceRecreated()
            renderedFrameTimestampsMs.clear()
            val isHw = codecName == QTI_HEVC_DECODER
            com.example.core.data.StartupPerfTracker.markCameraCodecCfg(label)
            onCodecSelected?.invoke(codecName)
            ConnectionTraceLog.ok(
                TraceTag.CODEC,
                "$label: active decoder=$codecName (${if (isHw) "HW" else "SW"}) ${width}x$height csd0=${csd0.size}B maxIn=${maxInputBytes}B"
            )
            updateState(
                DecoderLadderState(
                    stage = stage,
                    activeCodecName = codecName,
                    isHwDecoder = isHw,
                    csd0Ready = true,
                    idrSeen = true,
                    awaitingIdr = true,
                    isRendering = false,
                    liveFps = 0f,
                    bitrateKbps = HevcGateMath.computeSlidingBitrateKbps(bitrateSamples, System.currentTimeMillis()),
                    droppedFrames = droppedFramesCount,
                    droppedFirstIdrCount = gateSm.droppedFirstIdrCount,
                    idrGatePFrameDrops = greenGuardDropCount,
                    greenFrameCount = gateSm.greenFrameCount,
                    firstFrameGreenPct = firstFrameGreenPct,
                    lastGreenPct = lastGreenPct,
                    timeToFirstRenderedFrameMs = firstFrameRenderedMs,
                    timeToFirstCleanFrameMs = firstCleanFrameMs,
                    codecExceptionCount = codecExceptionCount,
                    streamGapCount = gateSm.streamGapCount,
                    lastIdrWaitMs = lastIdrWaitMs,
                    gopDurationSec = lastGopDurationSec,
                    videoWidth = width,
                    videoHeight = height,
                    watchdogTripped = stage == DecoderStage.STAGE_3_SW_FALLBACK,
                    lastError = reason
                )
            )
            ConfigureOutcome(started = true, shouldFallbackToSw = false)
        } catch (ce: MediaCodec.CodecException) {
            codecExceptionCount++
            runCatching { created?.stop() }
            runCatching { created?.release() }
            ConnectionTraceLog.error(TraceTag.CODEC, "$label: CodecException configuring $codecName (code=${ce.errorCode})", ce)
            updateState(_state.value.copy(lastError = ce.message, codecExceptionCount = codecExceptionCount))
            ConfigureOutcome(started = false, shouldFallbackToSw = surface.isValid)
        } catch (iae: IllegalArgumentException) {
            runCatching { created?.stop() }
            runCatching { created?.release() }
            ConnectionTraceLog.warn(
                TraceTag.CODEC,
                "$label: skipped configure $codecName (${if (surface.isValid) "valid surface" else "surface detached"}): ${iae.message}"
            )
            updateState(_state.value.copy(lastError = iae.message))
            ConfigureOutcome(started = false, shouldFallbackToSw = false)
        } catch (err: Throwable) {
            runCatching { created?.stop() }
            runCatching { created?.release() }
            ConnectionTraceLog.error(TraceTag.CODEC, "$label: failed to configure $codecName", err)
            updateState(_state.value.copy(lastError = err.message))
            ConfigureOutcome(started = false, shouldFallbackToSw = false)
        }
    }

    private fun onFrameRenderedInternal() {
        val now = System.currentTimeMillis()
        if (!hasRenderedFirstFrame) {
            hasRenderedFirstFrame = true
            firstFrameRenderedMs = (now - streamStartOrSwitchMs).coerceAtLeast(1L)
            watchdogJob?.cancel()
            watchdogJob = null
            renderedFrameTimestampsMs.clear()
            val dimText = spsDims?.let { "${it.width}x${it.height}" } ?: "${currentWidth}x$currentHeight"
            ConnectionTraceLog.ok(
                TraceTag.CODEC,
                "$label: first frame rendered in ${firstFrameRenderedMs}ms via ${_state.value.activeCodecName} ($dimText)"
            )
            onFirstFrameRendered?.invoke()
            scheduleGreenFrameMonitoring(codecGeneration)
            val pendingLabel = qualitySwitchLabel
            if (!qualitySwitchVerified && pendingLabel != null) {
                qualitySwitchVerified = true
                isSwitchingQuality = false
                qualityVerifyJob?.cancel()
                qualityVerifyJob = null
                val elapsed = (now - qualitySwitchStartMs).coerceAtLeast(1L)
                ConnectionTraceLog.verifyOk(
                    label,
                    "Switch to $pendingLabel",
                    "SPS=$dimText decoded via ${_state.value.activeCodecName}",
                    elapsed
                )
            }
        }
        renderedFrameTimestampsMs.addLast(now)
        val prev = _state.value
        val nextW = spsDims?.width ?: currentWidth
        val nextH = spsDims?.height ?: currentHeight
        val clearStaleError = firstCleanFrameMs > 0L && (now - streamStartOrSwitchMs) > 10_000L && prev.lastError != null
        val stateChanged = !prev.isRendering ||
            prev.awaitingIdr != gateSm.awaitingIdr ||
            prev.videoWidth != nextW ||
            prev.videoHeight != nextH ||
            clearStaleError
        if (!stateChanged && (now - lastTelemetryEmitMs < TELEMETRY_EMIT_INTERVAL_MS)) {
            return
        }
        val slidingFps = HevcGateMath.computeSlidingFps(renderedFrameTimestampsMs, now, windowMs = 1000L)
        val bitrate = HevcGateMath.computeSlidingBitrateKbps(bitrateSamples, now)
        updateState(
            prev.copy(
                isRendering = true,
                awaitingIdr = gateSm.awaitingIdr,
                liveFps = slidingFps,
                bitrateKbps = bitrate,
                lastError = if (clearStaleError) null else prev.lastError,
                droppedFrames = droppedFramesCount,
                droppedFirstIdrCount = gateSm.droppedFirstIdrCount,
                idrGatePFrameDrops = greenGuardDropCount,
                greenFrameCount = gateSm.greenFrameCount,
                firstFrameGreenPct = firstFrameGreenPct,
                lastGreenPct = lastGreenPct,
                timeToFirstRenderedFrameMs = firstFrameRenderedMs,
                timeToFirstCleanFrameMs = firstCleanFrameMs,
                codecExceptionCount = codecExceptionCount,
                streamGapCount = gateSm.streamGapCount,
                lastIdrWaitMs = lastIdrWaitMs,
                gopDurationSec = lastGopDurationSec,
                videoWidth = nextW,
                videoHeight = nextH
            ),
            throttle = true
        )
    }

    private fun scheduleGreenFrameMonitoring(generation: Long) {
        greenProbeJob?.cancel()
        val sampler = greenFrameSampler ?: return
        greenProbeJob = scope.launch(Dispatchers.Default) {
            // Immediate post-first-frame sample
            delay(120L)
            val initialPct = runCatching { sampler.invoke() }.getOrNull()
            if (initialPct != null) {
                commandChannel.trySend(DecoderCmd.GreenSampleResult(generation, initialPct, isInitial = true))
            }
            // Once per second for 6s after start or quality switch
            repeat(6) {
                delay(1_000L)
                val pct = runCatching { sampler.invoke() }.getOrNull()
                if (pct != null) {
                    commandChannel.trySend(DecoderCmd.GreenSampleResult(generation, pct, isInitial = false))
                }
            }
        }
    }

    private fun handleGreenSampleResult(generation: Long, greenPct: Float, isInitial: Boolean) {
        if (generation != codecGeneration) return
        lastGreenPct = greenPct
        if (isInitial || firstFrameGreenPct < 0f) {
            firstFrameGreenPct = greenPct
        }
        val isGreen = greenPct > 65f
        val now = System.currentTimeMillis()
        if (!isGreen) {
            gateSm.onCleanFrameRendered()
            if (firstCleanFrameMs <= 0L) {
                firstCleanFrameMs = (now - streamStartOrSwitchMs).coerceAtLeast(1L)
                com.example.core.data.StartupPerfTracker.markCameraCleanFrame(label)
                ConnectionTraceLog.ok(
                    TraceTag.CODEC,
                    "$label: clean frame confirmed (${"%.1f".format(greenPct)}% green) in ${firstCleanFrameMs}ms via ${_state.value.activeCodecName}"
                )
            }
            publishTelemetryCopy(now)
            return
        }

        val isHw = _state.value.isHwDecoder
        val shouldFallback = gateSm.onGreenFrameDetected(isHw)
        ConnectionTraceLog.warn(
            TraceTag.CODEC,
            "$label: GREEN_FRAME pct=${"%.1f".format(greenPct)}% decoder=${_state.value.activeCodecName} res=${currentWidth}x$currentHeight (hits=${gateSm.greenFrameCount}, fallback=$shouldFallback)"
        )
        val s = currentSurface
        val c = cachedCsd0
        val resW = spsDims?.width ?: currentWidth
        val resH = spsDims?.height ?: currentHeight
        val resKey = resolutionKey(resW, resH)
        releaseCodecInternal()
        if (shouldFallback && isHw) {
            markSwFallback(resKey)
            ConnectionTraceLog.warn(
                TraceTag.CODEC,
                "$label: 2 consecutive GREEN_FRAME hits on $QTI_HEVC_DECODER ($resKey) -> session fallback to $SW_HEVC_DECODER"
            )
        }
        if (s != null && s.isValid && c != null) {
            val nextCodec = if (shouldFallback || !isHw || resKey in swFallbackResolutions) SW_HEVC_DECODER else QTI_HEVC_DECODER
            val nextStage = if (nextCodec == SW_HEVC_DECODER) DecoderStage.STAGE_3_SW_FALLBACK else DecoderStage.STAGE_2_QTI_HW
            configureAndStartInternal(nextCodec, s, resW, resH, c, nextStage, "GREEN_FRAME recovery")
        }
    }

    private fun publishTelemetryCopy(now: Long = System.currentTimeMillis()) {
        updateState(
            _state.value.copy(
                awaitingIdr = gateSm.awaitingIdr,
                bitrateKbps = HevcGateMath.computeSlidingBitrateKbps(bitrateSamples, now),
                droppedFrames = droppedFramesCount,
                droppedFirstIdrCount = gateSm.droppedFirstIdrCount,
                idrGatePFrameDrops = greenGuardDropCount,
                greenFrameCount = gateSm.greenFrameCount,
                firstFrameGreenPct = firstFrameGreenPct,
                lastGreenPct = lastGreenPct,
                timeToFirstRenderedFrameMs = firstFrameRenderedMs,
                timeToFirstCleanFrameMs = firstCleanFrameMs,
                codecExceptionCount = codecExceptionCount,
                streamGapCount = gateSm.streamGapCount,
                lastIdrWaitMs = lastIdrWaitMs,
                gopDurationSec = lastGopDurationSec
            ),
            throttle = true
        )
    }

    private fun releaseCodecInternal() {
        watchdogJob?.cancel()
        watchdogJob = null
        greenProbeJob?.cancel()
        greenProbeJob = null
        hasQueuedIdrIntoActiveCodec = false
        gateSm.onSurfaceRecreated()
        val active = codec
        codec = null
        codecGeneration++
        if (active != null) {
            runCatching { active.stop() }
            runCatching { active.release() }
        }
    }

    private fun hasVpsSpsPps(data: ByteArray): Boolean =
        containsNalType(data, 32) && containsNalType(data, 33) && containsNalType(data, 34)

    private fun markSwFallback(resKey: String) {
        swFallbackResolutions.add(resKey)
        swFallbackResolutionsSnapshot = swFallbackResolutions.toSet()
    }

    private fun isSpsMatchingExpected(): Boolean {
        val expW = expectedWidth
        val expH = expectedHeight
        if (expW == null || expH == null) return true
        val dims = spsDims ?: return false
        return dims.width == expW && dims.height == expH
    }

    private fun resolutionKey(width: Int, height: Int): String = "${width}x${height}"

    fun hasRequiredAnnexBHeaders(frame: ByteArray): Boolean {
        val hasVps = containsNalType(frame, 32)
        val hasSps = containsNalType(frame, 33)
        val hasPps = containsNalType(frame, 34)
        val hasIdr = containsNalType(frame, 19, 20)
        return hasVps && hasSps && hasPps && hasIdr
    }

    private fun extractAndCacheHeaders(frame: ByteArray): HeaderExtractResult {
        var frameVps: ByteArray? = null
        var frameSps: ByteArray? = null
        var framePps: ByteArray? = null
        var frameSpsDims: HevcSpsParser.SpsDimensions? = null
        var hasIncompatibleSps = false
        val expW = expectedWidth
        val expH = expectedHeight

        // Zero-allocation scan across Annex-B start codes; copy only parameter-set NALs (32/33/34).
        val n = frame.size
        var i = 0
        var prevStart = -1
        var prevScLen = 0
        while (i + 3 <= n) {
            val is4 = i + 3 < n && frame[i] == 0.toByte() && frame[i + 1] == 0.toByte() && frame[i + 2] == 0.toByte() && frame[i + 3] == 1.toByte()
            val is3 = !is4 && frame[i] == 0.toByte() && frame[i + 1] == 0.toByte() && frame[i + 2] == 1.toByte()
            if (is4 || is3) {
                if (prevStart >= 0 && i - prevStart >= 5) {
                    val nalType = (frame[prevStart + prevScLen].toInt() shr 1) and 0x3F
                    if (nalType == 32 || nalType == 33 || nalType == 34) {
                        val nal = frame.copyOfRange(prevStart, i)
                        when (nalType) {
                            32 -> frameVps = nal
                            33 -> {
                                val parsedDims = HevcSpsParser.parseDimensionsFromAnnexBNal(nal)
                                if (parsedDims != null) frameSpsDims = parsedDims
                                if (expW != null && expH != null && parsedDims != null &&
                                    (parsedDims.width != expW || parsedDims.height != expH)
                                ) {
                                    hasIncompatibleSps = true
                                    if (!loggedSpsMismatch) {
                                        loggedSpsMismatch = true
                                        ConnectionTraceLog.info(
                                            TraceTag.CODEC,
                                            "$label: dropping incompatible ${parsedDims.width}x${parsedDims.height} SPS while expecting ${expW}x$expH"
                                        )
                                    }
                                } else {
                                    frameSps = nal
                                }
                            }
                            34 -> framePps = nal
                        }
                    }
                }
                prevStart = i
                prevScLen = if (is4) 4 else 3
                i += prevScLen
            } else {
                i++
            }
        }
        if (prevStart >= 0 && n - prevStart >= 5) {
            val nalType = (frame[prevStart + prevScLen].toInt() shr 1) and 0x3F
            if (nalType == 32 || nalType == 33 || nalType == 34) {
                val nal = frame.copyOfRange(prevStart, n)
                when (nalType) {
                    32 -> frameVps = nal
                    33 -> {
                        val parsedDims = HevcSpsParser.parseDimensionsFromAnnexBNal(nal)
                        if (parsedDims != null) frameSpsDims = parsedDims
                        if (expW != null && expH != null && parsedDims != null &&
                            (parsedDims.width != expW || parsedDims.height != expH)
                        ) {
                            hasIncompatibleSps = true
                            if (!loggedSpsMismatch) {
                                loggedSpsMismatch = true
                                ConnectionTraceLog.info(
                                    TraceTag.CODEC,
                                    "$label: dropping incompatible ${parsedDims.width}x${parsedDims.height} SPS while expecting ${expW}x$expH"
                                )
                            }
                        } else {
                            frameSps = nal
                        }
                    }
                    34 -> framePps = nal
                }
            }
        }

        // Strict per-frame SPS gate: never cache VPS/SPS/PPS or overwrite spsDims from an incompatible frame.
        if (hasIncompatibleSps) {
            return HeaderExtractResult(frameSpsDims = frameSpsDims, hasIncompatibleSps = true)
        }

        var updated = false
        if (frameVps != null) {
            vpsNal = frameVps
            updated = true
        }
        if (frameSps != null) {
            spsNal = frameSps
            if (frameSpsDims != null) {
                spsDims = frameSpsDims
                if (codec == null || (expW != null && expH != null && frameSpsDims.width == expW && frameSpsDims.height == expH)) {
                    currentWidth = frameSpsDims.width
                    currentHeight = frameSpsDims.height
                }
            }
            updated = true
        }
        if (framePps != null) {
            ppsNal = framePps
            updated = true
        }

        val v = vpsNal
        val s = spsNal
        val p = ppsNal
        if (updated && v != null && s != null && p != null && isSpsMatchingExpected()) {
            val out = ByteArrayOutputStream(v.size + s.size + p.size)
            out.write(v); out.write(s); out.write(p)
            val built = out.toByteArray()
            cachedCsd0 = built
            if (!loggedCsd0) {
                loggedCsd0 = true
                val dimStr = spsDims?.let { " ${it.width}x${it.height}" }.orEmpty()
                ConnectionTraceLog.ok(
                    TraceTag.CODEC,
                    "$label: VPS(${v.size}B) + SPS(${s.size}B$dimStr) + PPS(${p.size}B) -> csd-0=${built.size}B"
                )
            }
        }
        return HeaderExtractResult(frameSpsDims = frameSpsDims, hasIncompatibleSps = false)
    }

    internal fun evaluateFrameSpsGateForTest(
        frame: ByteArray,
        expW: Int?,
        expH: Int?
    ): HeaderExtractResult {
        expectedWidth = expW
        expectedHeight = expH
        return extractAndCacheHeaders(frame)
    }

    internal fun cachedSpsDimsForTest(): HevcSpsParser.SpsDimensions? = spsDims

    private fun splitAnnexBNals(data: ByteArray): List<ByteArray> {
        val starts = mutableListOf<Int>()
        var i = 0
        while (i + 3 < data.size) {
            val is4 = data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()
            val is3 = !is4 && data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()
            if (is4 || is3) {
                starts.add(i)
                i += if (is4) 4 else 3
            } else i++
        }
        if (starts.isEmpty()) return emptyList()
        val result = mutableListOf<ByteArray>()
        for (idx in starts.indices) {
            val from = starts[idx]
            val to = if (idx + 1 < starts.size) starts[idx + 1] else data.size
            result.add(data.copyOfRange(from, to))
        }
        return result
    }

    private fun containsNalType(frame: ByteArray, vararg types: Int): Boolean {
        var i = 0
        while (i + 4 < frame.size) {
            val is4 = frame[i] == 0.toByte() && frame[i + 1] == 0.toByte() && frame[i + 2] == 0.toByte() && frame[i + 3] == 1.toByte()
            val is3 = !is4 && frame[i] == 0.toByte() && frame[i + 1] == 0.toByte() && frame[i + 2] == 1.toByte()
            if (is4 || is3) {
                val nalIndex = if (is4) i + 4 else i + 3
                if (nalIndex < frame.size) {
                    val nalType = (frame[nalIndex].toInt() shr 1) and 0x3F
                    if (types.any { it == nalType }) return true
                }
                i = nalIndex
            } else i++
        }
        return false
    }

    private fun updateState(next: DecoderLadderState, throttle: Boolean = false) {
        val prev = _state.value
        val stateChanged = prev.isRendering != next.isRendering ||
            prev.activeCodecName != next.activeCodecName ||
            prev.csd0Ready != next.csd0Ready ||
            prev.awaitingIdr != next.awaitingIdr ||
            prev.videoWidth != next.videoWidth ||
            prev.videoHeight != next.videoHeight
        _state.value = next
        val now = System.currentTimeMillis()
        if (!throttle || stateChanged || (now - lastTelemetryEmitMs >= TELEMETRY_EMIT_INTERVAL_MS)) {
            lastTelemetryEmitMs = now
            onTelemetry?.invoke(next)
        }
    }

    private fun hasCodec(name: String): Boolean = runCatching {
        MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.any { !it.isEncoder && it.name == name }
    }.getOrDefault(false)

    companion object {
        const val QTI_HEVC_DECODER = "c2.qti.hevc.decoder"
        const val SW_HEVC_DECODER = "c2.android.hevc.decoder"
        const val MAX_INPUT_SIZE_2K = 1_048_576
        const val MAX_INPUT_SIZE_360P = 262_144
        const val BLACK_FRAME_WATCHDOG_MS = 3500L
        const val QUALITY_VERIFY_TIMEOUT_MS = 8000L
        const val INPUT_DEQUEUE_TIMEOUT_US = 10_000L
        const val TELEMETRY_EMIT_INTERVAL_MS = 600L // ~1.67 Hz steady-state UI updates (prevents 90Hz jank)
        const val MAX_PENDING_GOP_FRAMES = 21 // Latest IDR + up to 20 most recent frames
        const val CONTROL_QUEUE_CAPACITY = 96
        const val MAX_FRAME_QUEUE_CAPACITY = 60
    }
}
