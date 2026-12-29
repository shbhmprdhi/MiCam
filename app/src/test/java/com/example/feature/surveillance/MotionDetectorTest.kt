package com.example.feature.surveillance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionDetectorTest {

    private fun solidLuma(value: Int): IntArray =
        IntArray(MotionDetector.GRID_W * MotionDetector.GRID_H) { value }

    @Test
    fun firstFrameSeedsBaselineWithoutTrigger() {
        val det = MotionDetector()
        val r = det.analyzeLuma("ground", solidLuma(40))
        assertFalse(r.triggered)
        assertFalse(r.globalLuminanceFlip)
        assertEquals(0f, r.motionPct, 0.001f)
    }

    @Test
    fun timestampBandChangeIsAutoMaskedAndIgnored() {
        val det = MotionDetector()
        det.analyzeLuma("ground", solidLuma(20))

        // Change ONLY top-left timestamp band (y < 10%, x < 40%)
        val frame2 = solidLuma(20)
        val tsMaxY = (MotionDetector.GRID_H * MotionDetector.TIMESTAMP_BAND_HEIGHT_FRAC).toInt().coerceAtLeast(1)
        val tsMaxX = (MotionDetector.GRID_W * MotionDetector.TIMESTAMP_BAND_WIDTH_FRAC).toInt().coerceAtLeast(1)
        for (y in 0 until tsMaxY) {
            for (x in 0 until tsMaxX) {
                frame2[y * MotionDetector.GRID_W + x] = 240
            }
        }

        val r = det.analyzeLuma("ground", frame2, sensitivity = 0.9f)
        assertFalse(r.triggered)
        assertEquals(0, r.changedCells)
        assertTrue(r.maskedHits > 0)
    }

    @Test
    fun globalLuminanceFlipLikeIrSwitchIsRejected() {
        val det = MotionDetector()
        det.analyzeLuma("main", solidLuma(30))
        // >45% of entire frame shifts brightness suddenly (IR cut filter)
        val frame2 = solidLuma(180)
        val r = det.analyzeLuma("main", frame2, sensitivity = 0.8f)
        assertFalse(r.triggered)
        assertTrue(r.globalLuminanceFlip)
        assertEquals("IR_FLASH", r.irReason)
    }

    @Test
    fun uniformExposureShift25PctIsSuppressedAsIrFlash() {
        val det = MotionDetector()
        det.analyzeLuma("ground", solidLuma(80))
        // +25% uniform exposure/IR shift across the frame (80 -> 100 is +25% of 80; 80 -> 144 is +25% of 255)
        val frame2 = solidLuma(100)
        val r = det.analyzeLuma("ground", frame2, sensitivity = 0.55f)
        assertFalse(r.triggered)
        assertTrue(r.globalLuminanceFlip)
        assertEquals("IR_FLASH", r.irReason)
        assertNull(r.bbox)
        assertTrue(r.meanLumaDelta >= 18f)
    }

    @Test
    fun scatteredNoiseInAllFourCornersDoesNotProduceFullFrameBox() {
        val det = MotionDetector()
        det.analyzeLuma("ground", solidLuma(50))

        val frame2 = solidLuma(50)
        // Isolated single-pixel sensor noise specks near all 4 corners (no contiguous mass)
        val w = MotionDetector.GRID_W
        val corners = listOf(
            3 to 30, 1 to 34, 6 to 32,       // bottom-left specks
            62 to 2, 58 to 5, 60 to 8,       // top-right specks
            62 to 34, 57 to 30, 60 to 27,    // bottom-right specks
            28 to 1, 32 to 4, 35 to 2        // top-mid specks (outside ts auto-mask)
        )
        for ((x, y) in corners) {
            frame2[y * w + x] = 220
        }

        val r = det.analyzeLuma("ground", frame2, sensitivity = 0.85f)
        assertFalse(r.triggered)
        assertEquals(0, r.clusterCount)
        assertTrue(r.clusters.isEmpty())
        assertNull(r.bbox)
    }

    @Test
    fun twoSeparateMovingTargetsProduceTwoTightDistinctBoxes() {
        val det = MotionDetector()
        det.analyzeLuma("ground", solidLuma(40))

        val frame2 = solidLuma(40)
        val w = MotionDetector.GRID_W
        // Target 1: left-middle region (cols 5..14, rows 14..23 -> 10x10 = 100 cells)
        for (y in 14..23) {
            for (x in 5..14) {
                frame2[y * w + x] = 210
            }
        }
        // Target 2: right-bottom region (cols 46..56, rows 22..31 -> 11x10 = 110 cells)
        for (y in 22..31) {
            for (x in 46..56) {
                frame2[y * w + x] = 200
            }
        }

        val r = det.analyzeLuma("ground", frame2, sensitivity = 0.55f)
        assertTrue(r.triggered)
        assertFalse(r.globalLuminanceFlip)
        assertEquals(2, r.clusterCount)
        assertEquals(2, r.clusters.size)

        // Largest cluster sorted first (Target 2 on right, Target 1 on left)
        val rightBox = r.clusters[0].box
        val leftBox = r.clusters[1].box
        assertTrue("Right box should stay tight on right half: $rightBox", rightBox.x1 > 0.65f && rightBox.x2 < 0.95f)
        assertTrue("Left box should stay tight on left half: $leftBox", leftBox.x1 > 0.05f && leftBox.x2 < 0.30f)
        assertTrue("Boxes must not span full frame", rightBox.width < 0.35f && leftBox.width < 0.35f)
    }

    @Test
    fun localizedMotionProducesNormalizedBboxAndCentroid() {
        val det = MotionDetector()
        det.analyzeLuma("ground", solidLuma(40))

        val frame2 = solidLuma(40)
        // Draw a moving rectangle in the bottom-right quadrant (rows 20..29, cols 40..51)
        for (y in 20..29) {
            for (x in 40..51) {
                frame2[y * MotionDetector.GRID_W + x] = 200
            }
        }

        val r = det.analyzeLuma("ground", frame2, sensitivity = 0.55f)
        assertTrue(r.triggered)
        assertFalse(r.globalLuminanceFlip)
        val box = requireNotNull(r.bbox)
        val centroid = requireNotNull(r.centroid)
        assertTrue(box.x1 > 0.5f && box.y1 > 0.5f)
        assertTrue(centroid.x in 0.6f..0.85f)
    }

    @Test
    fun maskedZoneSuppressesMotionInsideThatCell() {
        val det = MotionDetector()
        det.analyzeLuma("ground", solidLuma(50))

        // Paint inside top-right cell (index 2: col 2, row 0)
        val frame2 = solidLuma(50)
        for (y in 2..10) {
            for (x in 45..60) {
                frame2[y * MotionDetector.GRID_W + x] = 220
            }
        }

        val maskedResult = det.analyzeLuma("ground", frame2, sensitivity = 0.8f, maskedZones3x3 = setOf(2))
        assertFalse(maskedResult.triggered)
        assertEquals(0, maskedResult.changedCells)
        assertTrue(maskedResult.maskedHits > 0)
    }
}
