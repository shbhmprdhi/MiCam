package com.example.core.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IdrGateStateMachineTest {

    @Test
    fun dropsPbFramesUntilCompleteIrapQueuedSuccessfully() {
        val sm = IdrGateStateMachine()
        assertTrue(sm.awaitingIdr)

        assertEquals(
            GateDecision.DROP_AWAITING_IDR,
            sm.evaluateFrame(isIrap = false, hasCompleteCsd0 = true, frameWidth = 640, frameHeight = 360, ptsUs = 100L)
        )
        assertEquals(
            GateDecision.DROP_INCOMPLETE_CSD,
            sm.evaluateFrame(isIrap = true, hasCompleteCsd0 = false, frameWidth = 640, frameHeight = 360, ptsUs = 200L)
        )
        assertEquals(
            GateDecision.ACCEPT,
            sm.evaluateFrame(isIrap = true, hasCompleteCsd0 = true, frameWidth = 640, frameHeight = 360, ptsUs = 300L)
        )

        // Queue failure MUST keep gate closed!
        sm.onQueueAttemptResult(isIrap = true, result = IdrQueueResult.DROPPED_NO_BUF, ptsUs = 300L)
        assertTrue(sm.awaitingIdr)
        assertEquals(1, sm.droppedFirstIdrCount)

        // Only OK opens the gate
        sm.onQueueAttemptResult(isIrap = true, result = IdrQueueResult.OK, ptsUs = 400L)
        assertFalse(sm.awaitingIdr)
        assertEquals(
            GateDecision.ACCEPT,
            sm.evaluateFrame(isIrap = false, hasCompleteCsd0 = true, frameWidth = 640, frameHeight = 360, ptsUs = 440L)
        )
    }

    @Test
    fun qualitySwitchRejectsStaleOldResAndAcceptsExpectedPtsReset() {
        val sm = IdrGateStateMachine()
        sm.onQualitySwitchRequested(width = 2304, height = 1296)
        assertTrue(sm.awaitingIdr)

        assertEquals(
            GateDecision.DROP_STALE_RES,
            sm.evaluateFrame(isIrap = true, hasCompleteCsd0 = true, frameWidth = 640, frameHeight = 360, ptsUs = 900L)
        )
        assertEquals(
            GateDecision.ACCEPT,
            sm.evaluateFrame(isIrap = true, hasCompleteCsd0 = true, frameWidth = 2304, frameHeight = 1296, ptsUs = 0L)
        )
        assertFalse(sm.ignoreNextPtsReset)
    }

    @Test
    fun triggersSwFallbackAfterTwoConsecutiveHwGreenHits() {
        val sm = IdrGateStateMachine()
        assertFalse(sm.onGreenFrameDetected(isHwDecoder = true))
        assertTrue(sm.awaitingIdr)
        assertTrue(sm.onGreenFrameDetected(isHwDecoder = true))
        assertEquals(2, sm.greenFrameCount)

        // Clean frame resets consecutive counter
        sm.onCleanFrameRendered()
        assertFalse(sm.onGreenFrameDetected(isHwDecoder = true))
        // SW hits never trigger HW fallback
        assertFalse(sm.onGreenFrameDetected(isHwDecoder = false))
    }

    @Test
    fun streamGapReclosesGate() {
        val sm = IdrGateStateMachine()
        sm.onQueueAttemptResult(isIrap = true, result = IdrQueueResult.OK, ptsUs = 100L)
        assertFalse(sm.awaitingIdr)

        sm.onStreamGap()
        assertTrue(sm.awaitingIdr)
        assertEquals(1, sm.streamGapCount)
    }
}
