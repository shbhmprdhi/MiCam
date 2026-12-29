package com.example.core.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class OpusHeaderBuilderTest {

    @Test
    fun buildsValid19ByteOpusHeadFor16kMono() {
        val head = OpusHeaderBuilder.buildOpusHead19()
        assertEquals(19, head.size)
        val magic = String(head, 0, 8, Charsets.US_ASCII)
        assertEquals("OpusHead", magic)
        assertEquals(1, head[8].toInt()) // version
        assertEquals(1, head[9].toInt()) // channels
        val buf = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, buf.getShort(10).toInt()) // pre-skip
        assertEquals(16_000, buf.getInt(12)) // sample rate
        assertEquals(0, buf.getShort(16).toInt()) // output gain
        assertEquals(0, head[18].toInt()) // channel mapping family
    }

    @Test
    fun buildsExactCsd1AndCsd2Buffers() {
        val csd1 = OpusHeaderBuilder.buildCsd1PreSkip()
        val csd2 = OpusHeaderBuilder.buildCsd2SeekPreRoll()
        assertEquals(8, csd1.size)
        assertEquals(8, csd2.size)
        assertEquals(0L, ByteBuffer.wrap(csd1).order(ByteOrder.LITTLE_ENDIAN).long)
        assertEquals(80_000_000L, ByteBuffer.wrap(csd2).order(ByteOrder.LITTLE_ENDIAN).long)
    }

    @Test
    fun computesPcm16RmsAccurately() {
        val silence = ByteArray(320)
        assertEquals(0, OpusHeaderBuilder.computePcm16Rms(silence))

        // Constant amplitude 1000 across 4 samples
        val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        repeat(4) { buf.putShort(1000) }
        val rms = OpusHeaderBuilder.computePcm16Rms(buf.array())
        assertTrue("Expected RMS ~1000, got $rms", rms in 999..1001)
    }
}
