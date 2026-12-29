package com.example.feature.surveillance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class ZoneAndCoordMapperTest {

    @Test
    fun normalizeRectClampsIntoUnitSquare() {
        val box = ZoneAndCoordMapper.normalizeRect(
            leftPx = -10f,
            topPx = 108f,
            rightPx = 397f,
            bottomPx = 400f,
            imageWidth = 640,
            imageHeight = 360
        )
        assertEquals(0f, box.x1, 0.001f)
        assertEquals(0.30f, box.y1, 0.001f)
        assertEquals(397f / 640f, box.x2, 0.001f)
        assertEquals(1f, box.y2, 0.001f)
    }

    @Test
    fun zoneMappingUsesEditable3x3Aliases() {
        val centerBox = NormBox(0.41f, 0.36f, 0.62f, 0.60f)
        assertEquals(4, ZoneAndCoordMapper.zoneIndexForPoint(centerBox.cx, centerBox.cy))
        assertEquals("Parking", ZoneAndCoordMapper.zoneNameForBox(centerBox, ZoneAndCoordMapper.GROUND_DEFAULT_ALIASES))

        val topCenterBox = NormBox(0.40f, 0.05f, 0.60f, 0.25f)
        assertEquals(1, ZoneAndCoordMapper.zoneIndexForPoint(topCenterBox.cx, topCenterBox.cy))
        assertEquals("Gate", ZoneAndCoordMapper.zoneNameForBox(topCenterBox, ZoneAndCoordMapper.GROUND_DEFAULT_ALIASES))
    }

    @Test
    fun pinpointCaptionMatchesRequestedFormat() {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata")).apply {
            set(2026, Calendar.DECEMBER, 24, 6, 42, 18)
            set(Calendar.MILLISECOND, 0)
        }
        val caption = ZoneAndCoordMapper.formatPinpointCaption(
            cameraName = "Ground Floor",
            label = "person",
            confidence = 0.89f,
            zoneName = "Gate",
            box = NormBox(0.41f, 0.30f, 0.62f, 0.86f),
            timestampMs = cal.timeInMillis
        )
        assertEquals("Ground Floor · Person (89%) · Gate (x:0.41–0.62, y:0.30–0.86) · 06:42:18 IST", caption)
    }

    @Test
    fun maskAndJsonRoundTripWorkCleanly() {
        val box = NormBox(0.15f, 0.25f, 0.45f, 0.75f)
        val encoded = ZoneAndCoordMapper.encodeBoxJson(box)
        val decoded = ZoneAndCoordMapper.decodeBoxJson(encoded)
        assertEquals(box.x1, decoded!!.x1, 0.0001f)
        assertEquals(box.y2, decoded.y2, 0.0001f)
        assertTrue(ZoneAndCoordMapper.isBoxMasked(box, setOf(ZoneAndCoordMapper.zoneIndexForPoint(box.cx, box.cy))))
        assertFalse(ZoneAndCoordMapper.isBoxMasked(box, setOf(8)))
    }
}
