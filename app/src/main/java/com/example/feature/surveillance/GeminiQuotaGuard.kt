package com.example.feature.surveillance

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Pure-Kotlin Free-Tier Gemini quota guard (JVM-testable).
 *
 * Enforces:
 * - Daily RPD cap (default `20`), resetting strictly at midnight `America/Los_Angeles` (PST/PDT).
 * - Minimum spacing between calls (default `15s` / ≤4 RPM).
 * - Zero automatic retries on HTTP `429` — marks quota exhausted until next reset or user switch.
 * - Formats next reset time in `IST` (e.g., `1:30 PM IST` in PST, `12:30 PM IST` in PDT).
 */
class GeminiQuotaGuard(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    data class QuotaSnapshot(
        val windowKey: String,
        val usedToday: Int,
        val dailyCap: Int,
        val remainingToday: Int,
        val nextResetIstLabel: String,
        val rateLimitedMessage: String?,
        val cooldownRemainingSec: Int
    )

    sealed class CheckResult {
        data object Allowed : CheckResult()
        data class Denied(val reason: String, val isDailyCap: Boolean, val waitSec: Int = 0) : CheckResult()
    }

    private var lastCallEpochMs: Long = 0L

    /**
     * Returns `yyyy-MM-dd` in `America/Los_Angeles` (handles DST automatically via JVM tzdb).
     */
    fun currentWindowKey(nowMs: Long = clockMs()): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = LA_TZ
        }
        return fmt.format(nowMs)
    }

    /**
     * Computes epoch millis for the next `00:00:00` midnight in `America/Los_Angeles`.
     */
    fun nextResetEpochMs(nowMs: Long = clockMs()): Long {
        val cal = Calendar.getInstance(LA_TZ).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_MONTH, 1)
        }
        return cal.timeInMillis
    }

    /**
     * Formats the next PST/PDT midnight reset into Indian Standard Time (e.g. `1:30 PM IST`).
     */
    fun formatNextResetInIst(nowMs: Long = clockMs()): String {
        val resetMs = nextResetEpochMs(nowMs)
        val fmt = SimpleDateFormat("h:mm a 'IST'", Locale.US).apply {
            timeZone = IST_TZ
        }
        return fmt.format(resetMs)
    }

    fun effectiveUsage(
        storedCount: Int,
        storedWindowKey: String,
        nowMs: Long = clockMs()
    ): Int {
        val todayKey = currentWindowKey(nowMs)
        return if (storedWindowKey == todayKey) storedCount.coerceAtLeast(0) else 0
    }

    fun snapshot(
        storedCount: Int,
        storedWindowKey: String,
        dailyCap: Int,
        minSpacingSec: Int,
        lastQuotaError: String?,
        nowMs: Long = clockMs()
    ): QuotaSnapshot {
        val key = currentWindowKey(nowMs)
        val used = effectiveUsage(storedCount, storedWindowKey, nowMs)
        val cap = dailyCap.coerceIn(1, 500)
        val waitMs = if (lastCallEpochMs > 0L) {
            (minSpacingSec.coerceAtLeast(1) * 1000L) - (nowMs - lastCallEpochMs)
        } else 0L
        val cooldownSec = if (waitMs > 0L) ((waitMs + 999L) / 1000L).toInt() else 0
        val errorInWindow = if (storedWindowKey == key && !lastQuotaError.isNullOrBlank()) lastQuotaError else null
        return QuotaSnapshot(
            windowKey = key,
            usedToday = used,
            dailyCap = cap,
            remainingToday = (cap - used).coerceAtLeast(0),
            nextResetIstLabel = formatNextResetInIst(nowMs),
            rateLimitedMessage = errorInWindow,
            cooldownRemainingSec = cooldownSec
        )
    }

    fun canMakeRequest(
        storedCount: Int,
        storedWindowKey: String,
        dailyCap: Int,
        minSpacingSec: Int,
        lastQuotaError: String?,
        nowMs: Long = clockMs()
    ): CheckResult {
        val snap = snapshot(storedCount, storedWindowKey, dailyCap, minSpacingSec, lastQuotaError, nowMs)
        if (!snap.rateLimitedMessage.isNullOrBlank()) {
            return CheckResult.Denied(
                reason = "Free-tier quota paused (HTTP 429). Resets at ${snap.nextResetIstLabel}.",
                isDailyCap = true
            )
        }
        if (snap.usedToday >= snap.dailyCap) {
            return CheckResult.Denied(
                reason = "Daily AI cap reached (${snap.usedToday}/${snap.dailyCap}). Resets at ${snap.nextResetIstLabel}.",
                isDailyCap = true
            )
        }
        if (snap.cooldownRemainingSec > 0) {
            return CheckResult.Denied(
                reason = "Pacing Free-Tier RPM — wait ${snap.cooldownRemainingSec}s.",
                isDailyCap = false,
                waitSec = snap.cooldownRemainingSec
            )
        }
        return CheckResult.Allowed
    }

    fun markRequestSent(nowMs: Long = clockMs()) {
        lastCallEpochMs = nowMs
    }

    companion object {
        val LA_TZ: TimeZone = TimeZone.getTimeZone("America/Los_Angeles")
        val IST_TZ: TimeZone = TimeZone.getTimeZone("Asia/Kolkata")
    }
}
