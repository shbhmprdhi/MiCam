package com.example.core.protocol

import com.example.core.media.HevcDecoderLadder
import com.example.core.media.HevcSpsParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class StreamAndDecoderRegressionTest {

    @Test
    fun staleSessionGeneration_cannotAssignConnectionEmitStatsOrDispatchFrames() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val emittedStats = mutableListOf<MissMediaStats>()
        val dispatchedFrames = mutableListOf<Int>()
        try {
            val client = Cs2MissClient(
                cameraId = "cam_test",
                cameraName = "Test Cam",
                networkMonitor = mockUnsafeNetworkMonitor(),
                scope = scope,
                onVideoAccessUnit = { data, _, _ -> dispatchedFrames.add(data.size) },
                onOpusAudioFrame = { _, _, _ -> },
                onStatsUpdate = { stats -> emittedStats.add(stats) }
            )

            val gen1 = client.beginSessionGenerationForTest()
            val gen2 = client.beginSessionGenerationForTest()

            assertTrue("Newer gen should be strictly monotonic", gen2 > gen1)
            assertFalse("Stale gen1 must not assign conn", client.tryAssignConnectionForTest(gen1, null))
            assertNull(client.currentConnectionForTest())

            client.emitStatsForGenerationForTest(gen1, ConnectionState.LIVE, "stale live", null)
            assertTrue("Stale gen1 must not emit stats", emittedStats.isEmpty())

            client.dispatchVideoForGenerationForTest(gen1, byteArrayOf(0, 0, 0, 1, 0x26), 1000L, true)
            assertTrue("Stale gen1 must not dispatch video frames", dispatchedFrames.isEmpty())

            // Active generation gen2 works normally
            assertTrue("Active gen2 should be allowed to assign conn", client.tryAssignConnectionForTest(gen2, null))
            client.emitStatsForGenerationForTest(gen2, ConnectionState.LIVE, "fresh live", null)
            assertEquals(1, emittedStats.size)
            assertEquals("fresh live", emittedStats[0].statusDetail)

            client.dispatchVideoForGenerationForTest(gen2, byteArrayOf(0, 0, 0, 1, 0x26), 2000L, true)
            assertEquals(1, dispatchedFrames.size)
            assertEquals(5, dispatchedFrames[0])
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun perFrameSpsGate_drops2kIdrWhenExpecting360pEvenAfter360pCachedSps() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val ladder = HevcDecoderLadder(scope = scope, label = "gate-test")
        try {
            val sps360p = buildSyntheticHevcSpsNal(width = 640, height = 360)
            val sps2k = buildSyntheticHevcSpsNal(width = 2304, height = 1296)
            val vps = byteArrayOf(0, 0, 0, 1, 0x40, 0x01, 0x0C, 0x01)
            val pps = byteArrayOf(0, 0, 0, 1, 0x44, 0x01, 0xC0.toByte(), 0x73)
            val idr = byteArrayOf(0, 0, 0, 1, 0x26, 0x01, 0xAF.toByte(), 0x00)

            assertEquals(640, HevcSpsParser.parseDimensionsFromAnnexBNal(sps360p)?.width)
            assertEquals(360, HevcSpsParser.parseDimensionsFromAnnexBNal(sps360p)?.height)
            assertEquals(2304, HevcSpsParser.parseDimensionsFromAnnexBNal(sps2k)?.width)
            assertEquals(1296, HevcSpsParser.parseDimensionsFromAnnexBNal(sps2k)?.height)

            val frame360p = vps + sps360p + pps + idr
            val frame2k = vps + sps2k + pps + idr

            // 1. Valid 640x360 frame populates cached spsDims
            val res360 = ladder.evaluateFrameSpsGateForTest(frame360p, expW = 640, expH = 360)
            assertFalse("360p frame must be accepted when expecting 640x360", res360.hasIncompatibleSps)
            assertEquals(640, res360.frameSpsDims?.width)
            assertEquals(360, res360.frameSpsDims?.height)
            assertEquals(640, ladder.cachedSpsDimsForTest()?.width)
            assertEquals(360, ladder.cachedSpsDimsForTest()?.height)

            // 2. Interleaved stale 2304x1296 IDR MUST be rejected immediately without overwriting cached spsDims
            val res2k = ladder.evaluateFrameSpsGateForTest(frame2k, expW = 640, expH = 360)
            assertTrue("2304x1296 IDR must be flagged incompatible while expecting 640x360", res2k.hasIncompatibleSps)
            assertEquals(2304, res2k.frameSpsDims?.width)
            assertEquals(1296, res2k.frameSpsDims?.height)
            assertNotNull(ladder.cachedSpsDimsForTest())
            assertEquals(640, ladder.cachedSpsDimsForTest()?.width)
            assertEquals(360, ladder.cachedSpsDimsForTest()?.height)
        } finally {
            ladder.close()
            scope.cancel()
        }
    }

    /**
     * Allocates a NetworkMonitor reference without invoking its Android Context constructor
     * so pure JVM tests can verify Cs2MissClient's session generation guards directly.
     */
    private fun mockUnsafeNetworkMonitor(): com.example.core.network.NetworkMonitor {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val f = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = f.get(null)
        val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocateInstance.invoke(unsafe, com.example.core.network.NetworkMonitor::class.java)
            as com.example.core.network.NetworkMonitor
    }

    /**
     * Builds a minimal valid Annex-B HEVC SPS NAL (type 33) matching HevcSpsParser.parseSpsRbsp.
     */
    private fun buildSyntheticHevcSpsNal(width: Int, height: Int): ByteArray {
        val bw = BitWriter()
        bw.writeBits(0, 4) // sps_video_parameter_set_id
        bw.writeBits(0, 3) // sps_max_sub_layers_minus1
        bw.writeBits(1, 1) // sps_temporal_id_nesting_flag

        // profile_tier_level(1, 0)
        bw.writeBits(0, 2) // general_profile_space
        bw.writeBits(0, 1) // general_tier_flag
        bw.writeBits(1, 5) // general_profile_idc (Main)
        repeat(4) { bw.writeBits(0, 8) } // general_profile_compatibility_flag[32]
        repeat(6) { bw.writeBits(0, 8) } // general_constraint_indicator flags[48]
        bw.writeBits(93, 8) // general_level_idc

        bw.writeUe(0) // sps_seq_parameter_set_id
        bw.writeUe(1) // chroma_format_idc = 4:2:0
        bw.writeUe(width) // pic_width_in_luma_samples
        bw.writeUe(height) // pic_height_in_luma_samples
        bw.writeBit(0) // conformance_window_flag = 0
        bw.alignByte()

        val rbsp = bw.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 1, 0x42, 0x01)) // Annex-B start code + HEVC NAL type 33 header
        var zeros = 0
        for (b in rbsp) {
            val ub = b.toInt() and 0xFF
            if (zeros == 2 && ub <= 3) {
                out.write(0x03)
                zeros = 0
            }
            out.write(ub)
            zeros = if (ub == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private class BitWriter {
        private val out = ByteArrayOutputStream()
        private var current = 0
        private var bitsInCurrent = 0

        fun writeBit(bit: Int) {
            current = (current shl 1) or (bit and 1)
            bitsInCurrent++
            if (bitsInCurrent == 8) {
                out.write(current)
                current = 0
                bitsInCurrent = 0
            }
        }

        fun writeBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                writeBit((value ushr i) and 1)
            }
        }

        fun writeUe(value: Int) {
            val codeNum = value + 1
            val bitLen = 32 - Integer.numberOfLeadingZeros(codeNum)
            repeat(bitLen - 1) { writeBit(0) }
            writeBits(codeNum, bitLen)
        }

        fun alignByte() {
            if (bitsInCurrent > 0) {
                writeBits(0, 8 - bitsInCurrent)
            }
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    @Test
    fun cs2MediaChannel_dropsOldestFrameOnOverflowWithoutThrowing() {
        var drops = 0
        val ch = Cs2DataChannel(
            pushSize = 4,
            popSize = 2,
            dropOldestOnFull = true,
            onOverflowDrop = { drops++ }
        )

        fun framed(tag: Byte): ByteArray = byteArrayOf(0, 0, 0, 1, tag)
        ch.push(framed(1))
        ch.push(framed(2))
        ch.push(framed(3))

        assertEquals(1, drops)
        assertEquals(2, ch.queuedCount())
        assertEquals(2.toByte(), ch.pop(10L)?.get(0))
        assertEquals(3.toByte(), ch.pop(10L)?.get(0))
    }
}
