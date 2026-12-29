package com.example.core.telegram

import java.util.ArrayDeque

/**
 * Pure-Kotlin Telegram Bot API pacing and size guardrails.
 * Injectable clock/sleeper allows deterministic offline JVM unit testing without `Thread.sleep`.
 */
class TelegramRateLimiter(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val sleeper: suspend (Long) -> Unit = { ms -> kotlinx.coroutines.delay(ms) },
    val minSpacingMs: Long = MIN_SPACING_MS
) {
    private val lock = Any()
    private var lastRequestMs: Long = Long.MIN_VALUE / 2
    private var backoffUntilMs: Long = 0L
    private val sendTimestampsMs = ArrayDeque<Long>()

    val maxCaptionLength: Int get() = MAX_CAPTION_LENGTH
    val maxUploadBytes: Long get() = MAX_UPLOAD_BYTES

    /**
     * Waits until both global minimum pacing (`>= 4,500 ms`), active `429` retry-after backoff,
     * and the `20 msgs/min` group sliding window are satisfied.
     */
    suspend fun acquireSlot(): Long {
        var totalSleptMs = 0L
        while (true) {
            val waitMs = synchronized(lock) {
                val now = clockMs()
                pruneOldTimestamps(now)
                val spacingWait = (lastRequestMs + minSpacingMs - now).coerceAtLeast(0L)
                val backoffWait = (backoffUntilMs - now).coerceAtLeast(0L)
                val windowWait = if (sendTimestampsMs.size >= MAX_MSGS_PER_MINUTE) {
                    val oldest = sendTimestampsMs.peekFirst() ?: now
                    ((oldest + WINDOW_MS) - now).coerceAtLeast(1L)
                } else 0L
                val maxWait = maxOf(spacingWait, backoffWait, windowWait)
                if (maxWait <= 0L) {
                    lastRequestMs = now
                    sendTimestampsMs.addLast(now)
                    0L
                } else {
                    maxWait
                }
            }
            if (waitMs <= 0L) break
            sleeper(waitMs)
            totalSleptMs += waitMs
        }
        return totalSleptMs
    }

    /**
     * Applies Telegram HTTP `429 Too Many Requests` backoff: sleeps `retry_after + 2s`.
     */
    suspend fun onRateLimited429(retryAfterSeconds: Int): Long {
        val safeSeconds = retryAfterSeconds.coerceIn(1, 3600)
        val waitMs = (safeSeconds + RETRY_AFTER_MARGIN_SEC) * 1_000L
        synchronized(lock) {
            val target = clockMs() + waitMs
            if (target > backoffUntilMs) backoffUntilMs = target
        }
        sleeper(waitMs)
        return waitMs
    }

    fun msgsInLastMinute(): Int = synchronized(lock) {
        pruneOldTimestamps(clockMs())
        sendTimestampsMs.size
    }

    fun validateUploadSize(bytes: Long): Boolean = bytes in 1L..MAX_UPLOAD_BYTES

    fun clampCaption(raw: String): String {
        val clean = raw.trim()
        return if (clean.length <= MAX_CAPTION_LENGTH) clean
        else clean.take(MAX_CAPTION_LENGTH - 1) + "…"
    }

    private fun pruneOldTimestamps(now: Long) {
        while (sendTimestampsMs.isNotEmpty()) {
            val head = sendTimestampsMs.peekFirst() ?: break
            if (now - head >= WINDOW_MS) {
                sendTimestampsMs.removeFirst()
            } else {
                break
            }
        }
    }

    companion object {
        const val MIN_SPACING_MS = 4_500L
        const val MAX_CAPTION_LENGTH = 1_024
        const val MAX_UPLOAD_BYTES = 48_000_000L
        const val MAX_MSGS_PER_MINUTE = 20
        const val RETRY_AFTER_MARGIN_SEC = 2
        const val WINDOW_MS = 60_000L
    }
}
