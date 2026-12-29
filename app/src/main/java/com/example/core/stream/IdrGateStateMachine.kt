package com.example.core.stream

enum class IdrQueueResult {
    OK,
    DROPPED_NO_BUF,
    TOO_BIG
}

enum class GateDecision {
    ACCEPT,
    DROP_AWAITING_IDR,
    DROP_STALE_RES,
    DROP_INCOMPLETE_CSD
}

/**
 * Pure-Kotlin state machine governing the strict first-IDR gate, resolution-switch reset,
 * stale-GOP rejection, CS2 sequence gaps, and consecutive HW green-frame fallback tracking.
 */
class IdrGateStateMachine {
    var awaitingIdr: Boolean = true
        private set
    var expectedWidth: Int? = null
        private set
    var expectedHeight: Int? = null
        private set
    var lastAcceptedPtsUs: Long = -1L
        private set
    var ignoreNextPtsReset: Boolean = false
        private set
    var greenFrameCount: Int = 0
        private set
    var consecutiveHwGreenTriggers: Int = 0
        private set
    var droppedFirstIdrCount: Int = 0
        private set
    var droppedPbCount: Long = 0L
        private set
    var streamGapCount: Int = 0
        private set

    fun onQualitySwitchRequested(width: Int, height: Int) {
        expectedWidth = width
        expectedHeight = height
        awaitingIdr = true
        ignoreNextPtsReset = true
        lastAcceptedPtsUs = -1L
        consecutiveHwGreenTriggers = 0
    }

    fun onSurfaceRecreated() {
        awaitingIdr = true
    }

    fun onStreamGap() {
        streamGapCount++
        awaitingIdr = true
    }

    fun evaluateFrame(
        isIrap: Boolean,
        hasCompleteCsd0: Boolean,
        frameWidth: Int?,
        frameHeight: Int?,
        ptsUs: Long
    ): GateDecision {
        // Reject stale old-resolution frames after a quality switch request
        val expW = expectedWidth
        val expH = expectedHeight
        if (expW != null && expH != null && frameWidth != null && frameHeight != null) {
            if (frameWidth != expW || frameHeight != expH) {
                if (!isIrap) droppedPbCount++
                return GateDecision.DROP_STALE_RES
            }
        }

        // Ignore expected timestamp reset right after a 360p <-> 2K switch
        if (ignoreNextPtsReset && isIrap && hasCompleteCsd0) {
            ignoreNextPtsReset = false
            lastAcceptedPtsUs = ptsUs
            return GateDecision.ACCEPT
        }

        if (awaitingIdr) {
            if (!isIrap) {
                droppedPbCount++
                return GateDecision.DROP_AWAITING_IDR
            }
            if (!hasCompleteCsd0) {
                return GateDecision.DROP_INCOMPLETE_CSD
            }
        }

        return GateDecision.ACCEPT
    }

    /**
     * Flips `awaitingIdr = false` strictly when an IRAP/IDR frame was actually queued (`OK`).
     * Never opens the gate on `DROPPED_NO_BUF` or `TOO_BIG`.
     */
    fun onQueueAttemptResult(isIrap: Boolean, result: IdrQueueResult, ptsUs: Long) {
        if (result == IdrQueueResult.OK) {
            if (isIrap) {
                awaitingIdr = false
                ignoreNextPtsReset = false
            }
            lastAcceptedPtsUs = ptsUs
        } else {
            if (isIrap && awaitingIdr) {
                droppedFirstIdrCount++
            }
            // Keep gate closed on failure so subsequent P/B frames never produce a green screen
            awaitingIdr = true
        }
    }

    /**
     * Records a green-frame detection event. Returns `true` when HW decoder should fall back
     * to SW (`c2.android.hevc.decoder`) for this camera/resolution session (2 consecutive hits).
     */
    fun onGreenFrameDetected(isHwDecoder: Boolean): Boolean {
        greenFrameCount++
        awaitingIdr = true
        if (isHwDecoder) {
            consecutiveHwGreenTriggers++
            return consecutiveHwGreenTriggers >= CONSECUTIVE_GREEN_FALLBACK_THRESHOLD
        }
        return false
    }

    fun onCleanFrameRendered() {
        consecutiveHwGreenTriggers = 0
    }

    fun resetAll() {
        awaitingIdr = true
        expectedWidth = null
        expectedHeight = null
        lastAcceptedPtsUs = -1L
        ignoreNextPtsReset = false
        greenFrameCount = 0
        consecutiveHwGreenTriggers = 0
        droppedFirstIdrCount = 0
        droppedPbCount = 0L
        streamGapCount = 0
    }

    companion object {
        const val CONSECUTIVE_GREEN_FALLBACK_THRESHOLD = 2
    }
}
