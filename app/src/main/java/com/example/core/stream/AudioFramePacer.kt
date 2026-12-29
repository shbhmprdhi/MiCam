package com.example.core.stream

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

/**
 * High-precision monotonic 20 ms audio frame pacer for outgoing camera speaker audio (`ch=3`).
 *
 * Replaces coarse coroutine `delay()` loops with `LockSupport.parkNanos(...)` on a dedicated
 * `THREAD_PRIORITY_AUDIO` thread and clamps missed deadlines forward after stalls so late
 * frames never burst-flood the camera speaker buffer.
 */
object AudioFramePacer {
    const val DEFAULT_INTERVAL_NS = AlarmAndToneSynthesizer.FRAME_DURATION_MS * 1_000_000L // 20 ms
    const val DEFAULT_PRE_BUFFER_FRAMES = 4 // ~80 ms speaker FIFO cushion
    const val DEFAULT_PRE_BUFFER_INTERVAL_NS = 5_000_000L // 5 ms lead-in spacing
    const val LATE_FRAME_THRESHOLD_NS = 25_000_000L // 25 ms

    data class DeadlineResult(
        val nextDeadlineNs: Long,
        val clamped: Boolean
    )

    data class PacingStats(
        val sentPkts: Int,
        val totalPkts: Int,
        val elapsedMs: Long,
        val avgGapMs: Double,
        val maxGapMs: Double,
        val lateFrames: Int,
        val clampedStalls: Int,
        val error: String?,
        val preBufferSent: Int = 0,
        val avgWriteMs: Double = 0.0,
        val maxWriteMs: Double = 0.0
    )

    class PacerHandle internal constructor(
        private val cancelled: AtomicBoolean,
        @Volatile private var worker: Thread?
    ) {
        fun cancel() {
            cancelled.set(true)
            worker?.let { LockSupport.unpark(it) }
        }

        internal fun attachWorker(thread: Thread) {
            worker = thread
            if (cancelled.get()) {
                LockSupport.unpark(thread)
            }
        }
    }

    /**
     * Computes the deadline for the next frame given the previous frame's scheduled deadline.
     * Allows at most 1 brief catch-up frame when slightly late (`0 < nowNs - idealNext <= intervalNs`);
     * when more than 1 full frame interval behind, clamps forward to `nowNs + intervalNs` to avoid
     * burst-flooding the speaker socket.
     */
    fun computeNextDeadlineNs(
        prevDeadlineNs: Long,
        nowNs: Long,
        intervalNs: Long = DEFAULT_INTERVAL_NS
    ): DeadlineResult {
        val idealNext = prevDeadlineNs + intervalNs
        return if (nowNs - idealNext > intervalNs) {
            DeadlineResult(nextDeadlineNs = nowNs + intervalNs, clamped = true)
        } else {
            DeadlineResult(nextDeadlineNs = idealNext, clamped = false)
        }
    }

    /**
     * Executes paced frame transmission synchronously on the calling thread.
     * Sends optional [preBufferFrames] lead-in frames spaced at [preBufferIntervalNs] to cushion
     * the camera speaker FIFO, then transitions cleanly to steady [intervalNs] pacing.
     * Steady-state gap/late/clamp stats exclude the intentional pre-buffer burst; write-time stats
     * cover every frame.
     */
    fun runPacedFramesBlocking(
        totalFrames: Int,
        intervalNs: Long = DEFAULT_INTERVAL_NS,
        preBufferFrames: Int = 0,
        preBufferIntervalNs: Long = DEFAULT_PRE_BUFFER_INTERVAL_NS,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        nanoTime: () -> Long = System::nanoTime,
        parkNanos: (Long) -> Unit = LockSupport::parkNanos,
        isStillActive: () -> String? = { null },
        sendFrame: (index: Int) -> String?,
        onFrameSent: (index: Int) -> Unit = {}
    ): PacingStats {
        if (totalFrames <= 0) {
            return PacingStats(0, 0, 0L, 0.0, 0.0, 0, 0, null)
        }
        val leadCount = preBufferFrames.coerceIn(0, totalFrames)
        val startNs = nanoTime()
        var nextDeadlineNs = startNs
        var lastSteadySendNs = 0L
        var steadySent = 0
        var sentPkts = 0
        var preBufferSent = 0
        var gapCount = 0
        var sumGapNs = 0L
        var maxGapNs = 0L
        var sumWriteNs = 0L
        var maxWriteNs = 0L
        var lateFrames = 0
        var clampedStalls = 0
        var error: String? = null

        for (i in 0 until totalFrames) {
            if (cancelled.get()) {
                error = "cancelled"
                break
            }
            val activeErr = isStillActive()
            if (activeErr != null) {
                error = activeErr
                break
            }
            val writeStartNs = nanoTime()
            val sendErr = sendFrame(i)
            val sendNowNs = nanoTime()
            val writeDurNs = (sendNowNs - writeStartNs).coerceAtLeast(0L)
            sumWriteNs += writeDurNs
            if (writeDurNs > maxWriteNs) maxWriteNs = writeDurNs

            if (sendErr != null) {
                error = sendErr
                break
            }

            val isPreBuffer = i < leadCount
            if (isPreBuffer) {
                preBufferSent++
            } else {
                if (steadySent > 0) {
                    val gapNs = (sendNowNs - lastSteadySendNs).coerceAtLeast(0L)
                    gapCount++
                    sumGapNs += gapNs
                    if (gapNs > maxGapNs) maxGapNs = gapNs
                    if (gapNs > LATE_FRAME_THRESHOLD_NS) lateFrames++
                }
                lastSteadySendNs = sendNowNs
                steadySent++
            }
            sentPkts++
            onFrameSent(i)

            if (i == totalFrames - 1) break

            val stepIntervalNs = if (i < leadCount - 1) {
                preBufferIntervalNs
            } else if (i == leadCount - 1) {
                // Transition smoothly from pre-buffer burst into steady 20 ms cadence
                nextDeadlineNs = sendNowNs
                preBufferIntervalNs
            } else {
                intervalNs
            }
            val deadline = computeNextDeadlineNs(nextDeadlineNs, sendNowNs, stepIntervalNs)
            if (i >= leadCount && deadline.clamped) clampedStalls++
            nextDeadlineNs = deadline.nextDeadlineNs

            while (!cancelled.get()) {
                val remainingNs = nextDeadlineNs - nanoTime()
                if (remainingNs <= 0L) break
                parkNanos(remainingNs)
            }
            if (i == leadCount - 1) {
                // Anchor steady-state deadline at the first real frame start
                nextDeadlineNs = nanoTime()
            }
        }

        val elapsedMs = ((nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
        val avgGapMs = if (gapCount > 0) (sumGapNs.toDouble() / gapCount.toDouble()) / 1_000_000.0 else 0.0
        val maxGapMs = maxGapNs.toDouble() / 1_000_000.0
        val avgWriteMs = if (sentPkts > 0) (sumWriteNs.toDouble() / sentPkts.toDouble()) / 1_000_000.0 else 0.0
        val maxWriteMs = maxWriteNs.toDouble() / 1_000_000.0
        return PacingStats(
            sentPkts = sentPkts,
            totalPkts = totalFrames,
            elapsedMs = elapsedMs,
            avgGapMs = avgGapMs,
            maxGapMs = maxGapMs,
            lateFrames = lateFrames,
            clampedStalls = clampedStalls,
            error = error,
            preBufferSent = preBufferSent,
            avgWriteMs = avgWriteMs,
            maxWriteMs = maxWriteMs
        )
    }

    /**
     * Launches paced frame transmission on a single dedicated daemon thread elevated to
     * `Process.THREAD_PRIORITY_AUDIO` (falling back safely to `Thread.MAX_PRIORITY` on JVM).
     */
    fun startAudioPriorityPacer(
        threadName: String,
        totalFrames: Int,
        intervalNs: Long = DEFAULT_INTERVAL_NS,
        preBufferFrames: Int = 0,
        preBufferIntervalNs: Long = DEFAULT_PRE_BUFFER_INTERVAL_NS,
        isStillActive: () -> String? = { null },
        sendFrame: (index: Int) -> String?,
        onFrameSent: (index: Int) -> Unit = {},
        onComplete: (PacingStats) -> Unit
    ): PacerHandle {
        val cancelled = AtomicBoolean(false)
        val handle = PacerHandle(cancelled = cancelled, worker = null)
        val thread = Thread({
            // Safe reflection-free fallback when running outside Android runtime (JVM unit tests)
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            }.onFailure {
                runCatching { Thread.currentThread().priority = Thread.MAX_PRIORITY }
            }
            val stats = runCatching {
                runPacedFramesBlocking(
                    totalFrames = totalFrames,
                    intervalNs = intervalNs,
                    preBufferFrames = preBufferFrames,
                    preBufferIntervalNs = preBufferIntervalNs,
                    cancelled = cancelled,
                    isStillActive = isStillActive,
                    sendFrame = sendFrame,
                    onFrameSent = onFrameSent
                )
            }.getOrElse { t ->
                PacingStats(0, totalFrames, 1L, 0.0, 0.0, 0, 0, t.message ?: t.javaClass.simpleName)
            }
            onComplete(stats)
        }, threadName).apply {
            isDaemon = true
        }
        handle.attachWorker(thread)
        thread.start()
        return handle
    }
}
