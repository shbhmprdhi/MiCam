package com.example.core.media

/**
 * Pure-Kotlin HEVC (H.265) SPS NAL parser (type 33).
 * Removes RBSP emulation prevention bytes (0x00 0x00 0x03 -> 0x00 0x00) and extracts
 * cropped output dimensions (width x height) matching MediaCodec configuration.
 */
object HevcSpsParser {

    data class SpsDimensions(
        val width: Int,
        val height: Int,
        val codedWidth: Int,
        val codedHeight: Int
    )

    fun parseDimensionsFromAnnexBNal(nalWithStartCode: ByteArray): SpsDimensions? {
        if (nalWithStartCode.size < 6) return null
        val startOffset = when {
            nalWithStartCode[0] == 0.toByte() && nalWithStartCode[1] == 0.toByte() &&
                nalWithStartCode[2] == 0.toByte() && nalWithStartCode[3] == 1.toByte() -> 4
            nalWithStartCode[0] == 0.toByte() && nalWithStartCode[1] == 0.toByte() &&
                nalWithStartCode[2] == 1.toByte() -> 3
            else -> 0
        }
        if (startOffset + 3 >= nalWithStartCode.size) return null
        val nalType = (nalWithStartCode[startOffset].toInt() shr 1) and 0x3F
        if (nalType != 33) return null // SPS only

        // Skip 2-byte HEVC NAL header
        val rbsp = removeEmulationPreventionBytes(nalWithStartCode, startOffset + 2)
        return runCatching { parseSpsRbsp(rbsp) }.getOrNull()
    }

    fun removeEmulationPreventionBytes(data: ByteArray, offset: Int = 0): ByteArray {
        val out = ByteArray(data.size - offset)
        var outLen = 0
        var zeros = 0
        for (i in offset until data.size) {
            val b = data[i].toInt() and 0xFF
            if (zeros == 2 && b == 3) {
                zeros = 0
                continue
            }
            out[outLen++] = data[i]
            zeros = if (b == 0) zeros + 1 else 0
        }
        return out.copyOf(outLen)
    }

    private fun parseSpsRbsp(rbsp: ByteArray): SpsDimensions? {
        val br = BitReader(rbsp)
        br.readBits(4) // sps_video_parameter_set_id
        val maxSubLayersMinus1 = br.readBits(3)
        br.readBits(1) // sps_temporal_id_nesting_flag

        // profile_tier_level(1, sps_max_sub_layers_minus1)
        br.readBits(2) // general_profile_space
        br.readBits(1) // general_tier_flag
        br.readBits(5) // general_profile_idc
        br.skipBits(32) // general_profile_compatibility_flag[32]
        br.skipBits(48) // general_constraint_indicator flags
        br.readBits(8) // general_level_idc

        val subLayerProfilePresent = BooleanArray(maxSubLayersMinus1)
        val subLayerLevelPresent = BooleanArray(maxSubLayersMinus1)
        for (i in 0 until maxSubLayersMinus1) {
            subLayerProfilePresent[i] = br.readBit() == 1
            subLayerLevelPresent[i] = br.readBit() == 1
        }
        if (maxSubLayersMinus1 > 0) {
            for (i in maxSubLayersMinus1 until 8) {
                br.readBits(2) // reserved_zero_2bits
            }
        }
        for (i in 0 until maxSubLayersMinus1) {
            if (subLayerProfilePresent[i]) {
                br.skipBits(88)
            }
            if (subLayerLevelPresent[i]) {
                br.skipBits(8)
            }
        }

        br.readUe() // sps_seq_parameter_set_id
        val chromaFormatIdc = br.readUe()
        if (chromaFormatIdc == 3) {
            br.readBit() // separate_colour_plane_flag
        }
        val picWidth = br.readUe()
        val picHeight = br.readUe()
        if (picWidth <= 0 || picHeight <= 0 || picWidth > 16384 || picHeight > 16384) {
            return null
        }

        val conformanceWindowFlag = br.readBit() == 1
        var cropLeft = 0
        var cropRight = 0
        var cropTop = 0
        var cropBottom = 0
        if (conformanceWindowFlag) {
            cropLeft = br.readUe()
            cropRight = br.readUe()
            cropTop = br.readUe()
            cropBottom = br.readUe()
        }

        val subWidthC = if (chromaFormatIdc == 1 || chromaFormatIdc == 2) 2 else 1
        val subHeightC = if (chromaFormatIdc == 1) 2 else 1
        val displayWidth = picWidth - subWidthC * (cropLeft + cropRight)
        val displayHeight = picHeight - subHeightC * (cropTop + cropBottom)
        if (displayWidth <= 0 || displayHeight <= 0) {
            return SpsDimensions(picWidth, picHeight, picWidth, picHeight)
        }
        return SpsDimensions(displayWidth, displayHeight, picWidth, picHeight)
    }

    private class BitReader(private val data: ByteArray) {
        private var bitOffset = 0

        fun readBit(): Int {
            val byteIdx = bitOffset ushr 3
            if (byteIdx >= data.size) throw IndexOutOfBoundsException("EOF in SPS")
            val shift = 7 - (bitOffset and 7)
            bitOffset++
            return (data[byteIdx].toInt() ushr shift) and 1
        }

        fun readBits(count: Int): Int {
            var value = 0
            repeat(count) {
                value = (value shl 1) or readBit()
            }
            return value
        }

        fun skipBits(count: Int) {
            bitOffset += count
            if (bitOffset > data.size * 8) throw IndexOutOfBoundsException("EOF skipping bits in SPS")
        }

        fun readUe(): Int {
            var leadingZeros = 0
            while (readBit() == 0) {
                leadingZeros++
                if (leadingZeros > 31) throw IllegalArgumentException("Invalid Exp-Golomb code")
            }
            if (leadingZeros == 0) return 0
            return ((1 shl leadingZeros) - 1) + readBits(leadingZeros)
        }
    }
}
