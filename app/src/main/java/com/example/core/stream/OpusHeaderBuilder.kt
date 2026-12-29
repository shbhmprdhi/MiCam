package com.example.core.stream

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Pure JVM RFC 7845 `OpusHead` builder (`16 kHz`, mono, version `1`) and MediaCodec CSD helpers.
 * - `csd-0`: exact 19-byte `OpusHead`
 * - `csd-1`: pre-skip (`0L` ns, 8-byte LE)
 * - `csd-2`: seek pre-roll (`80_000_000L` ns, 8-byte LE)
 */
object OpusHeaderBuilder {
    const val SAMPLE_RATE_HZ = 16_000
    const val CHANNELS = 1
    const val OPUS_VERSION = 1
    const val PRE_SKIP_SAMPLES = 0
    const val PRE_SKIP_NS = 0L
    const val SEEK_PRE_ROLL_NS = 80_000_000L

    fun buildOpusHead19(
        channels: Int = CHANNELS,
        sampleRateHz: Int = SAMPLE_RATE_HZ,
        preSkip: Int = PRE_SKIP_SAMPLES
    ): ByteArray {
        val buf = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        buf.put('O'.code.toByte())
        buf.put('p'.code.toByte())
        buf.put('u'.code.toByte())
        buf.put('s'.code.toByte())
        buf.put('H'.code.toByte())
        buf.put('e'.code.toByte())
        buf.put('a'.code.toByte())
        buf.put('d'.code.toByte())
        buf.put(OPUS_VERSION.toByte())
        buf.put(channels.toByte())
        buf.putShort(preSkip.toShort())
        buf.putInt(sampleRateHz)
        buf.putShort(0.toShort())
        buf.put(0.toByte())
        return buf.array()
    }

    fun buildCsd1PreSkip(): ByteArray = buildLongLe8(PRE_SKIP_NS)

    fun buildCsd2SeekPreRoll(): ByteArray = buildLongLe8(SEEK_PRE_ROLL_NS)

    fun buildLongLe8(value: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()

    fun computePcm16Rms(pcmBytes: ByteArray, length: Int = pcmBytes.size): Int {
        val sampleCount = length / 2
        if (sampleCount <= 0) return 0
        var sumSq = 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = pcmBytes[i].toInt() and 0xFF
            val hi = pcmBytes[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toDouble()
            sumSq += sample * sample
            i += 2
        }
        return sqrt(sumSq / sampleCount).toInt().coerceIn(0, 32767)
    }
}
