package com.example.core.protocol

import com.example.core.media.HevcSpsParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CameraSafetyAndCodecTest {

    @Test
    fun missAllowlist_permitsOnlyVerifiedOpcodes() {
        val permitted = listOf(0x100, 0x102, 0x103, 0x104, 0x105, 0x106, 0x108, 0x10B, 0x110, 0x112)
        for (op in permitted) {
            assertTrue("Expected 0x${op.toString(16)} to be allowed", MissAllowlist.isAllowed(op))
            MissAllowlist.requireAllowed(op)
        }

        val blocked = listOf(0x101, 0x107, 0x109, 0x10A, 0x10C, 0x10D, 0x10E, 0x10F, 0x111, 0x113, 0x1FF, 0x999)
        for (op in blocked) {
            assertFalse("Expected 0x${op.toString(16)} to be blocked", MissAllowlist.isAllowed(op))
            try {
                MissAllowlist.requireAllowed(op)
                fail("Expected SecurityException for 0x${op.toString(16)}")
            } catch (_: SecurityException) {
                // expected
            }
        }
    }

    @Test
    fun rdtAllowlist_permitsOnly156AndBlocks11() {
        listOf(1, 5, 6).forEach { RdtAllowlist.requireAllowed(it) }

        listOf(0, 2, 3, 4, 7, 10, 11, 12, 99).forEach { id ->
            try {
                RdtAllowlist.requireAllowed(id)
                fail("Expected RDT $id to be rejected")
            } catch (_: SecurityException) {
                // expected for 11
            } catch (_: IllegalArgumentException) {
                // expected for unmapped IDs
            }
        }
    }

    @Test
    fun miioSafetyPolicy_blocksSiid4AndDangerousRpcs() {
        MiioSafetyPolicy.requireAllowedMethod("miIO.info")
        MiioSafetyPolicy.requireAllowedMethod("get_properties")
        MiioSafetyPolicy.requireAllowedMethod("set_properties")
        listOf(2, 3, 6, 8).forEach { MiioSafetyPolicy.requireAllowedWrite(it, 1) }

        val blockedMethods = listOf(
            "set_motor",
            "miIO.ota",
            "miIO.reboot",
            "miIO.restore",
            "factory_reset",
            "firmware_upgrade",
            "format_sd",
            "flash_image"
        )
        for (method in blockedMethods) {
            try {
                MiioSafetyPolicy.requireAllowedMethod(method)
                fail("Expected SecurityException for method $method")
            } catch (_: SecurityException) {
                // expected
            }
        }

        // SIID 4 (microSD) is strictly read-only
        MiioSafetyPolicy.requireAllowedRead(4)
        try {
            MiioSafetyPolicy.requireAllowedWrite(4, 1)
            fail("Expected SecurityException writing SIID 4")
        } catch (_: SecurityException) {
            // expected
        }
    }

    @Test
    fun ptzCommandHelper_mapsRelativeOperationsAndCooldown() {
        assertEquals(PtzCommandHelper.OP_PAN_LEFT, PtzCommandHelper.mapDeltaToOperation(-1, 0))
        assertEquals(PtzCommandHelper.OP_PAN_RIGHT, PtzCommandHelper.mapDeltaToOperation(1, 0))
        assertEquals(PtzCommandHelper.OP_TILT_UP, PtzCommandHelper.mapDeltaToOperation(0, 1))
        assertEquals(PtzCommandHelper.OP_TILT_DOWN, PtzCommandHelper.mapDeltaToOperation(0, -1))
        assertNull(PtzCommandHelper.mapDeltaToOperation(0, 0))
        assertEquals("""{"operation":3}""", PtzCommandHelper.buildPayloadJson(3))

        var fakeNow = 1000L
        val limiter = CameraRateLimiter(ptzCooldownMs = 350L, miioWriteCooldownMs = 300L, clockMs = { fakeNow })
        assertNull(limiter.tryAcquirePtz("cam1"))
        // Single in-flight rejection
        assertNotNull(limiter.tryAcquirePtz("cam1"))
        limiter.releasePtz("cam1")
        // Cooldown rejection before 350ms
        fakeNow += 200L
        assertNotNull(limiter.tryAcquirePtz("cam1"))
        // Allowed once 350ms elapsed
        fakeNow += 150L
        assertNull(limiter.tryAcquirePtz("cam1"))
        limiter.releasePtz("cam1")

        // miIO 300ms throttle
        assertEquals(0L, limiter.tryAcquireMiioWrite("cam1"))
        fakeNow += 120L
        assertEquals(180L, limiter.tryAcquireMiioWrite("cam1"))
        fakeNow += 180L
        assertEquals(0L, limiter.tryAcquireMiioWrite("cam1"))
    }

    @Test
    fun rollbackGuard_tracksAndConsumesOriginalValue() {
        val guard = TemporaryWriteRollbackGuard()
        guard.recordBeforeWrite("groundfloor", 8, 1, "50", "siren test")
        // Subsequent write should keep original value (putIfAbsent)
        guard.recordBeforeWrite("groundfloor", 8, 1, "100", "nested write")
        val pending = guard.consumeAllForCamera("groundfloor")
        assertEquals(1, pending.size)
        assertEquals("50", pending[0].originalValue)
        assertTrue(guard.pendingForCamera("groundfloor").isEmpty())
    }

    @Test
    fun hevcSpsParser_parses640x360And2304x1296WithRbspAndCrop() {
        // Verify emulation prevention byte removal: 00 00 03 01 -> 00 00 01
        val escaped = byteArrayOf(0x00, 0x00, 0x03, 0x01, 0x00, 0x00, 0x03, 0x03)
        assertArrayEquals(byteArrayOf(0x00, 0x00, 0x01, 0x00, 0x00, 0x03), HevcSpsParser.removeEmulationPreventionBytes(escaped))

        // Synthesize minimal HEVC SPS NALs matching 640x368 cropped to 640x360, and 2304x1296
        val sps360p = buildSyntheticHevcSpsNal(codedWidth = 640, codedHeight = 368, cropBottom = 4) // subHeightC=2 => 8px bottom crop
        val dims360p = HevcSpsParser.parseDimensionsFromAnnexBNal(sps360p)
        assertNotNull(dims360p)
        assertEquals(640, dims360p!!.width)
        assertEquals(360, dims360p.height)
        assertEquals(640, dims360p.codedWidth)
        assertEquals(368, dims360p.codedHeight)

        val sps2k = buildSyntheticHevcSpsNal(codedWidth = 2304, codedHeight = 1296, cropBottom = 0)
        val dims2k = HevcSpsParser.parseDimensionsFromAnnexBNal(sps2k)
        assertNotNull(dims2k)
        assertEquals(2304, dims2k!!.width)
        assertEquals(1296, dims2k.height)
    }

    @Test
    fun connectionTraceLog_recordsUserAndVerifyOutcomes() {
        ConnectionTraceLog.clear()
        ConnectionTraceLog.userAction("GroundFloor", "PTZ Tilt Up (op=3)")
        ConnectionTraceLog.verifyOk("GroundFloor", "PTZ Tilt Up", "0x113 ret=0 angle=12 elevation=5", 84L)
        ConnectionTraceLog.verifyTimeout("MainFloor", "Switch to 2K", "awaiting 2304x1296 SPS", 8000L)

        val entries = ConnectionTraceLog.snapshotNow()
        assertEquals(3, entries.size)
        assertEquals(TraceTag.USER, entries[0].tag)
        assertEquals(TraceTag.VERIFY, entries[1].tag)
        assertTrue(entries[1].message.contains("VERIFIED"))
        assertTrue(entries[2].message.contains("TIMEOUT"))
    }

    private fun buildSyntheticHevcSpsNal(codedWidth: Int, codedHeight: Int, cropBottom: Int): ByteArray {
        val bits = StringBuilder()
        fun writeBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bits.append((value ushr i) and 1)
        }
        fun writeUe(value: Int) {
            val code = value + 1
            val len = 32 - Integer.numberOfLeadingZeros(code)
            repeat(len - 1) { bits.append('0') }
            writeBits(code, len)
        }

        writeBits(0, 4) // vps_id
        writeBits(0, 3) // max_sub_layers_minus1
        writeBits(1, 1) // temporal_id_nesting_flag
        // profile_tier_level(1, 0): 96 bits total
        writeBits(0, 2) // profile_space
        writeBits(0, 1) // tier_flag
        writeBits(1, 5) // Main profile_idc = 1
        repeat(32) { bits.append('0') } // compat flags
        repeat(48) { bits.append('0') } // constraint flags
        writeBits(120, 8) // level_idc
        writeUe(0) // sps_id
        writeUe(1) // chroma_format_idc = 1 (4:2:0)
        writeUe(codedWidth)
        writeUe(codedHeight)
        if (cropBottom > 0) {
            writeBits(1, 1) // conformance_window_flag
            writeUe(0); writeUe(0); writeUe(0); writeUe(cropBottom)
        } else {
            writeBits(0, 1)
        }
        // Pad to byte boundary
        while (bits.length % 8 != 0) bits.append('0')

        val rbsp = ByteArray(bits.length / 8) { idx ->
            bits.substring(idx * 8, idx * 8 + 8).toInt(2).toByte()
        }
        // Annex-B start code + 2-byte HEVC SPS header (nalType = 33 -> 0x42, 0x01)
        return byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x42, 0x01) + rbsp
    }
}
