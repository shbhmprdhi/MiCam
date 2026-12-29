package com.example.core.telegram

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramRateLimiterTest {

    @Test
    fun enforcesMinimumSpacingBetweenRequests() = runBlocking {
        var fakeNow = 10_000L
        val sleeps = mutableListOf<Long>()
        val limiter = TelegramRateLimiter(
            clockMs = { fakeNow },
            sleeper = { ms ->
                sleeps.add(ms)
                fakeNow += ms
            },
            minSpacingMs = 4_500L
        )

        assertEquals(0L, limiter.acquireSlot())
        fakeNow += 1_000L
        val slept = limiter.acquireSlot()
        assertEquals(3_500L, slept)
        assertEquals(listOf(3_500L), sleeps)
    }

    @Test
    fun applies429BackoffWithTwoSecondMargin() = runBlocking {
        var fakeNow = 0L
        var lastSleep = 0L
        val limiter = TelegramRateLimiter(
            clockMs = { fakeNow },
            sleeper = { ms ->
                lastSleep = ms
                fakeNow += ms
            }
        )

        val backoff = limiter.onRateLimited429(retryAfterSeconds = 7)
        assertEquals(9_000L, backoff)
        assertEquals(9_000L, lastSleep)
    }

    @Test
    fun validatesUploadSizeAndClampsCaption() {
        val limiter = TelegramRateLimiter()
        assertTrue(limiter.validateUploadSize(1_024L))
        assertTrue(limiter.validateUploadSize(48_000_000L))
        assertFalse(limiter.validateUploadSize(0L))
        assertFalse(limiter.validateUploadSize(48_000_001L))

        val huge = "x".repeat(1_500)
        val clamped = limiter.clampCaption(huge)
        assertEquals(1_024, clamped.length)
        assertTrue(clamped.endsWith("…"))
    }
}
