package com.example.core.stream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HevcAnnexBParserTest {

    private fun nal4(nalType: Int, payload: ByteArray = byteArrayOf(0x01, 0x02)): ByteArray {
        val hdr = ((nalType shl 1) and 0x7E).toByte()
        return byteArrayOf(0, 0, 0, 1, hdr, 0x01) + payload
    }

    private fun nal3(nalType: Int, payload: ByteArray = byteArrayOf(0x01, 0x02)): ByteArray {
        val hdr = ((nalType shl 1) and 0x7E).toByte()
        return byteArrayOf(0, 0, 1, hdr, 0x01) + payload
    }

    @Test
    fun splits3Byte4ByteAndMixedStartCodes() {
        val mixed = nal3(32) + nal4(33) + nal3(34) + nal4(19)
        val nals = HevcAnnexBParser.splitNals(mixed)
        assertEquals(listOf(32, 33, 34, 19), nals.map { it.type })
        assertEquals(listOf(3, 4, 3, 4), nals.map { it.startCodeLength })
    }

    @Test
    fun detectsAllIrapKeyframesAndRejectsNonIrap() {
        for (irap in 16..21) {
            assertTrue("Expected IRAP for NAL $irap", HevcAnnexBParser.containsIrap(nal4(irap)))
        }
        assertFalse(HevcAnnexBParser.containsIrap(nal4(1))) // TRAIL_R
        assertFalse(HevcAnnexBParser.containsIrap(nal4(32))) // VPS
        assertFalse(HevcAnnexBParser.containsIrap(nal4(33))) // SPS
    }

    @Test
    fun buildsStrict4ByteCsd0FromParamSets() {
        val vps = nal3(32)
        val sps = nal3(33)
        val pps = nal4(34)
        assertNull(HevcAnnexBParser.buildCsd0(vps, sps, null))

        val csd0 = HevcAnnexBParser.buildCsd0(vps, sps, pps)
        assertNotNull(csd0)
        val parsed = HevcAnnexBParser.splitNals(csd0!!)
        assertEquals(listOf(32, 33, 34), parsed.map { it.type })
        assertTrue(parsed.all { it.startCodeLength == 4 })
    }

    @Test
    fun prependsInlineParamSetsWhenMissingOnIrap() {
        val vps = nal3(32)
        val sps = nal3(33)
        val pps = nal3(34)
        val idrOnly = nal3(20)
        val out = HevcAnnexBParser.prependInlineParamSetsIfMissing(idrOnly, vps, sps, pps)
        val parsed = HevcAnnexBParser.parseAccessUnit(out)
        assertTrue(parsed.hasVps && parsed.hasSps && parsed.hasPps && parsed.hasIrap)
        assertEquals(listOf(32, 33, 34, 20), parsed.nalTypes)
    }

    @Test
    fun to4ByteStartCodeNormalizes3ByteAndRaw() {
        val three = byteArrayOf(0, 0, 1, 0x40, 0x01)
        val expected = byteArrayOf(0, 0, 0, 1, 0x40, 0x01)
        assertArrayEquals(expected, HevcAnnexBParser.to4ByteStartCode(three))
        assertArrayEquals(expected, HevcAnnexBParser.to4ByteStartCode(expected))
    }

    @Test
    fun parseSpsDimensionsHandlesCorruptInputSafely() {
        assertNull(HevcAnnexBParser.parseSpsDimensions(byteArrayOf()))
        assertNull(HevcAnnexBParser.parseSpsDimensions(byteArrayOf(0, 0, 0, 1, 0x42, 0x01)))
    }
}
