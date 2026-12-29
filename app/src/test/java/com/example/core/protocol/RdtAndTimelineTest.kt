package com.example.core.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RdtAndTimelineTest {

    @Test
    fun parseRdt6Timeline_parses8ByteLeRecordsAndFiltersDedupsSorts() {
        val t1 = 1_766_200_000L
        val t2 = 1_766_200_060L
        val t3 = 1_766_200_120L

        val buf = ByteBuffer.allocate(8 * 5).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(t3.toInt()); buf.putInt(0x01)
        buf.putInt(t1.toInt()); buf.putInt(0x02)
        buf.putInt(0); buf.putInt(0x99) // bogus epoch should be filtered
        buf.putInt(t2.toInt()); buf.putInt(0x03)
        buf.putInt(t1.toInt()); buf.putInt(0x04) // duplicate should be deduped

        val parsed = RdtProtocol.parseRdt6Timeline(buf.array())
        assertEquals(3, parsed.size)
        assertEquals(listOf(t1, t2, t3), parsed.map { it.startSec })
    }

    @Test
    fun encodeTimestampAndBuildRequestFrame_enforcesNonZero4ByteLeForRdt1And5() {
        val ts = 1_766_205_000L
        val body = RdtProtocol.encodeTimestampBody(ts)
        assertEquals(4, body.size)
        assertEquals(ts.toInt(), ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).int)

        val frame5 = RdtProtocol.buildRequestFrame(RdtAllowlist.RDT_JPEG_THUMB_640X360, body)
        assertEquals(12, frame5.size)
        val wrapped = ByteBuffer.wrap(frame5).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(5, wrapped.int)
        assertEquals(4, wrapped.int)
        assertEquals(ts.toInt(), wrapped.int)

        val frame6 = RdtProtocol.buildRequestFrame(RdtAllowlist.RDT_TIMELINE_INDEX_LE)
        assertEquals(8, frame6.size)
        assertArrayEquals(byteArrayOf(6, 0, 0, 0, 0, 0, 0, 0), frame6)

        listOf(0L, -1L).forEach { badTs ->
            try {
                RdtProtocol.encodeTimestampBody(badTs)
                fail("Expected IllegalArgumentException for rdt_start_sec=$badTs")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }

        // Empty body must be rejected for RDT 1 and RDT 5
        listOf(RdtAllowlist.RDT_MP4_CLIP, RdtAllowlist.RDT_JPEG_THUMB_640X360).forEach { cmd ->
            try {
                RdtProtocol.buildRequestFrame(cmd, ByteArray(0))
                fail("Expected IllegalArgumentException for empty body on RDT $cmd")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun parseHeader12_decodesCommandPayloadLengthAndStatus() {
        val raw = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(5)
            .putInt(0)
            .putInt(0)
            .array()
        val hdr = RdtProtocol.parseHeader12(raw)
        assertEquals(5, hdr.commandId)
        assertEquals(0, hdr.payloadLength)
        assertEquals(0, hdr.status)

        val clipHdr = RdtProtocol.parseHeader12(
            ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(1)
                .putInt(18_500_000)
                .putInt(0)
                .array()
        )
        assertEquals(1, clipHdr.commandId)
        assertEquals(18_500_000, clipHdr.payloadLength)
        assertEquals(0, clipHdr.status)
    }

    @Test
    fun detectMissingGaps_ignoresUpTo90sAndDetectsLongerOutages() {
        val base = 1_766_210_000L
        val records = listOf(
            RdtProtocol.RdtTimelineRecord(base, 0),
            RdtProtocol.RdtTimelineRecord(base + 60L, 0),     // normal 60s
            RdtProtocol.RdtTimelineRecord(base + 150L, 0),    // exact 90s -> ignored
            RdtProtocol.RdtTimelineRecord(base + 241L, 0),    // 91s -> detected
            RdtProtocol.RdtTimelineRecord(base + 3_241L, 0)   // 3000s (50m) -> detected
        )
        val gaps = RdtProtocol.detectMissingGaps(records)
        assertEquals(2, gaps.size)
        assertEquals(91L, gaps[0].gapDurationSec)
        assertEquals(3000L, gaps[1].gapDurationSec)
        assertEquals("50m gap", RdtProtocol.formatGapDurationShort(gaps[1].gapDurationSec))
        assertEquals("1h 5m gap", RdtProtocol.formatGapDurationShort(3900L))
    }

    @Test
    fun isValidJpeg_acceptsValidSoiEoiAndTrailingZeroPadding() {
        val valid = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())
        val padded = valid + byteArrayOf(0x00, 0x00, 0x00)
        val badStart = byteArrayOf(0x00, 0xD8.toByte(), 0x01, 0xFF.toByte(), 0xD9.toByte())
        val badEnd = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0x03)

        assertTrue(RdtProtocol.isValidJpeg(valid))
        assertTrue(RdtProtocol.isValidJpeg(padded))
        assertFalse(RdtProtocol.isValidJpeg(badStart))
        assertFalse(RdtProtocol.isValidJpeg(badEnd))
        assertFalse(RdtProtocol.isValidJpeg(byteArrayOf()))
    }

    @Test
    fun inspectMp4File_detectsFaststartAndHvc1OrHev1AndNonFaststart() {
        val fastFile = File.createTempFile("micam_fast_", ".mp4")
        val slowFile = File.createTempFile("micam_slow_", ".mp4")
        try {
            fastFile.writeBytes(
                buildMp4Box("ftyp", "isom".toByteArray(Charsets.US_ASCII)) +
                    buildMp4Box("moov", "____hvc1____".toByteArray(Charsets.US_ASCII)) +
                    buildMp4Box("mdat", ByteArray(32))
            )
            val fastReport = RdtProtocol.inspectMp4File(fastFile)
            assertTrue(fastReport.isValidMp4)
            assertTrue(fastReport.isFaststart)
            assertEquals("hvc1", fastReport.codecTag)
            assertEquals(listOf("ftyp", "moov", "mdat"), fastReport.boxOrder)

            slowFile.writeBytes(
                buildMp4Box("ftyp", "isom".toByteArray(Charsets.US_ASCII)) +
                    buildMp4Box("mdat", ByteArray(32)) +
                    buildMp4Box("moov", "____hev1____".toByteArray(Charsets.US_ASCII))
            )
            val slowReport = RdtProtocol.inspectMp4File(slowFile)
            assertTrue(slowReport.isValidMp4)
            assertFalse(slowReport.isFaststart)
            assertEquals("hev1", slowReport.codecTag)
            assertEquals(listOf("ftyp", "mdat", "moov"), slowReport.boxOrder)
        } finally {
            fastFile.delete()
            slowFile.delete()
        }
    }

    @Test
    fun istFormattingAndTelegramDeepLink_workCorrectly() {
        // 2025-12-20 06:30:00 UTC == 2025-12-20 12:00:00 IST
        val epochSec = 1_766_212_200L
        assertEquals("2025-12-20", RdtProtocol.formatIstDate(epochSec))
        assertEquals("12:00:00", RdtProtocol.formatIstTime(epochSec))
        assertEquals("12:00", RdtProtocol.formatIstHourMinute(epochSec))
        assertEquals(12, RdtProtocol.formatIstHour(epochSec))

        val sampleChat = listOf("-10", "0", "1234567890").joinToString("")
        assertEquals(
            "https://t.me/c/1234567890/101/42",
            RdtProtocol.buildTelegramDeepLink(sampleChat, 101L, 42L)
        )
        assertNull(RdtProtocol.buildTelegramDeepLink("-100", 101L, 42L))
        assertNull(RdtProtocol.buildTelegramDeepLink(sampleChat, 101L, null))
    }

    @Test
    fun allowlists_blockCommand11AndUnmappedOpcodes() {
        try {
            RdtAllowlist.requireAllowed(11)
            fail("Expected RDT 11 to be blocked")
        } catch (_: SecurityException) {
            // expected
        }
        assertFalse(MissAllowlist.isAllowed(0x114))
        assertTrue(MissAllowlist.isAllowed(0x112))
    }

    private fun buildMp4Box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(8 + payload.size)
        val size = 8 + payload.size
        out.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(size).array())
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        return out.toByteArray()
    }
}
