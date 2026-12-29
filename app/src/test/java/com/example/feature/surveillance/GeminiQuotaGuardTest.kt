package com.example.feature.surveillance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class GeminiQuotaGuardTest {

    @Test
    fun pstWinterResetDisplaysOneThirtyPmIst() {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("America/Los_Angeles")).apply {
            set(2026, Calendar.DECEMBER, 24, 10, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val guard = GeminiQuotaGuard { cal.timeInMillis }
        assertEquals("2026-12-24", guard.currentWindowKey())
        assertEquals("1:30 PM IST", guard.formatNextResetInIst())
    }

    @Test
    fun usageResetsWhenLosAngelesDateAdvances() {
        val guard = GeminiQuotaGuard { 0L }
        assertEquals(18, guard.effectiveUsage(18, "2026-12-23", nowMs = laMs(2026, Calendar.DECEMBER, 23, 23, 55)))
        assertEquals(0, guard.effectiveUsage(18, "2026-12-23", nowMs = laMs(2026, Calendar.DECEMBER, 24, 0, 5)))
    }

    @Test
    fun dailyCapAndMinSpacingAnd429AreEnforced() {
        var now = laMs(2026, Calendar.DECEMBER, 24, 8, 0)
        val guard = GeminiQuotaGuard { now }
        val key = guard.currentWindowKey(now)

        // First call allowed
        assertTrue(guard.canMakeRequest(5, key, 20, 15, null, now) is GeminiQuotaGuard.CheckResult.Allowed)
        guard.markRequestSent(now)

        // 5s later denied by min spacing
        val spacing = guard.canMakeRequest(6, key, 20, 15, null, now + 5_000L)
        assertTrue(spacing is GeminiQuotaGuard.CheckResult.Denied)
        assertEquals(10, (spacing as GeminiQuotaGuard.CheckResult.Denied).waitSec)

        // 16s later allowed again
        now += 16_000L
        assertTrue(guard.canMakeRequest(6, key, 20, 15, null, now) is GeminiQuotaGuard.CheckResult.Allowed)

        // Daily cap hit
        val capped = guard.canMakeRequest(20, key, 20, 15, null, now)
        assertTrue(capped is GeminiQuotaGuard.CheckResult.Denied && capped.isDailyCap)

        // HTTP 429 error stops automatic calls immediately
        val limited = guard.canMakeRequest(2, key, 20, 15, "HTTP 429 quota reached", now)
        assertTrue(limited is GeminiQuotaGuard.CheckResult.Denied && limited.isDailyCap)
    }

    private fun laMs(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        Calendar.getInstance(TimeZone.getTimeZone("America/Los_Angeles")).apply {
            set(year, month, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
}
