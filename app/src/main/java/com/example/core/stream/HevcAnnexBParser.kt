package com.example.core.stream

import com.example.core.media.HevcSpsParser
import java.io.ByteArrayOutputStream

/**
 * Pure-Kotlin Annex-B HEVC (H.265) bitstream parser.
 * - Handles 3-byte (`00 00 01`), 4-byte (`00 00 00 01`), and mixed start codes
 * - Computes NAL unit type via `(headerByte and 0x7E) shr 1`
 * - Recognizes all IRAP keyframes: BLA (`16–18`), `IDR_W_RADL` (`19`), `IDR_N_LP` (`20`), `CRA_NUT` (`21`)
 * - Builds strict 4-byte start-code `csd-0` (`VPS + SPS + PPS`)
 * - Safely parses cropped SPS width/height without throwing on truncated/corrupt input
 */
object HevcAnnexBParser {
    const val NAL_BLA_W_LP = 16
    const val NAL_BLA_W_RADL = 17
    const val NAL_BLA_N_LP = 18
    const val NAL_IDR_W_RADL = 19
    const val NAL_IDR_N_LP = 20
    const val NAL_CRA_NUT = 21
    const val NAL_VPS = 32
    const val NAL_SPS = 33
    const val NAL_PPS = 34

    data class AnnexBNal(
        val type: Int,
        val startCodeLength: Int,
        val data: ByteArray
    ) {
        val isIrap: Boolean get() = isIrapNalType(type)
        val isParamSet: Boolean get() = type == NAL_VPS || type == NAL_SPS || type == NAL_PPS
    }

    data class ParsedAccessUnit(
        val nals: List<AnnexBNal>,
        val nalTypes: List<Int>,
        val hasVps: Boolean,
        val hasSps: Boolean,
        val hasPps: Boolean,
        val hasIrap: Boolean,
        val dominantStartCodeLen: Int
    )

    fun isIrapNalType(nalType: Int): Boolean = nalType in NAL_BLA_W_LP..NAL_CRA_NUT

    fun nalTypeOfByte(headerByte: Byte): Int = ((headerByte.toInt() and 0x7E) shr 1)

    fun startsWithStartCode(data: ByteArray): Boolean = startCodeLengthAt(data, 0) > 0

    fun startCodeLengthAt(data: ByteArray, index: Int): Int {
        if (index < 0 || index + 3 > data.size) return 0
        if (index + 4 <= data.size &&
            data[index] == 0.toByte() &&
            data[index + 1] == 0.toByte() &&
            data[index + 2] == 0.toByte() &&
            data[index + 3] == 1.toByte()
        ) {
            return 4
        }
        if (data[index] == 0.toByte() &&
            data[index + 1] == 0.toByte() &&
            data[index + 2] == 1.toByte()
        ) {
            return 3
        }
        return 0
    }

    fun splitNals(data: ByteArray): List<AnnexBNal> {
        if (data.size < 4) return emptyList()
        val starts = ArrayList<Pair<Int, Int>>(8)
        var i = 0
        while (i + 3 <= data.size) {
            val scLen = startCodeLengthAt(data, i)
            if (scLen > 0) {
                starts.add(i to scLen)
                i += scLen
            } else {
                i++
            }
        }
        if (starts.isEmpty()) return emptyList()
        val out = ArrayList<AnnexBNal>(starts.size)
        for (idx in starts.indices) {
            val (from, scLen) = starts[idx]
            val to = if (idx + 1 < starts.size) starts[idx + 1].first else data.size
            val hdrIdx = from + scLen
            if (hdrIdx >= to) continue
            val nalType = nalTypeOfByte(data[hdrIdx])
            out.add(AnnexBNal(type = nalType, startCodeLength = scLen, data = data.copyOfRange(from, to)))
        }
        return out
    }

    fun parseAccessUnit(data: ByteArray): ParsedAccessUnit {
        val nals = splitNals(data)
        val types = nals.map { it.type }
        val dominantSc = nals.firstOrNull { it.isIrap }?.startCodeLength
            ?: nals.firstOrNull()?.startCodeLength
            ?: 0
        return ParsedAccessUnit(
            nals = nals,
            nalTypes = types,
            hasVps = NAL_VPS in types,
            hasSps = NAL_SPS in types,
            hasPps = NAL_PPS in types,
            hasIrap = types.any(::isIrapNalType),
            dominantStartCodeLen = dominantSc
        )
    }

    fun containsIrap(data: ByteArray): Boolean {
        var i = 0
        while (i + 3 < data.size) {
            val scLen = startCodeLengthAt(data, i)
            if (scLen > 0) {
                val hdrIdx = i + scLen
                if (hdrIdx < data.size && isIrapNalType(nalTypeOfByte(data[hdrIdx]))) {
                    return true
                }
                i = hdrIdx
            } else {
                i++
            }
        }
        return false
    }

    fun containsNalType(data: ByteArray, vararg types: Int): Boolean {
        var i = 0
        while (i + 3 < data.size) {
            val scLen = startCodeLengthAt(data, i)
            if (scLen > 0) {
                val hdrIdx = i + scLen
                if (hdrIdx < data.size) {
                    val nalType = nalTypeOfByte(data[hdrIdx])
                    if (types.any { it == nalType }) return true
                }
                i = hdrIdx
            } else {
                i++
            }
        }
        return false
    }

    fun to4ByteStartCode(nal: ByteArray): ByteArray {
        val scLen = startCodeLengthAt(nal, 0)
        return when (scLen) {
            4 -> nal
            3 -> {
                val out = ByteArray(nal.size + 1)
                out[0] = 0
                System.arraycopy(nal, 0, out, 1, nal.size)
                out
            }
            else -> {
                val out = ByteArray(nal.size + 4)
                out[3] = 1
                System.arraycopy(nal, 0, out, 4, nal.size)
                out
            }
        }
    }

    /**
     * Builds a strict 4-byte-start-code Annex-B `csd-0` (`VPS + SPS + PPS`).
     * Returns null if any parameter set is missing or empty.
     */
    fun buildCsd0(vps: ByteArray?, sps: ByteArray?, pps: ByteArray?): ByteArray? {
        if (vps == null || sps == null || pps == null) return null
        if (vps.isEmpty() || sps.isEmpty() || pps.isEmpty()) return null
        val v4 = to4ByteStartCode(vps)
        val s4 = to4ByteStartCode(sps)
        val p4 = to4ByteStartCode(pps)
        val out = ByteArrayOutputStream(v4.size + s4.size + p4.size)
        out.write(v4)
        out.write(s4)
        out.write(p4)
        return out.toByteArray()
    }

    /**
     * Extracts `csd-0` (`VPS + SPS + PPS`) directly from an Annex-B access unit if all three exist.
     */
    fun extractCsd0FromAccessUnit(data: ByteArray): ByteArray? {
        val nals = splitNals(data)
        val vps = nals.firstOrNull { it.type == NAL_VPS }?.data
        val sps = nals.firstOrNull { it.type == NAL_SPS }?.data
        val pps = nals.firstOrNull { it.type == NAL_PPS }?.data
        return buildCsd0(vps, sps, pps)
    }

    fun prependInlineParamSetsIfMissing(
        frame: ByteArray,
        vps: ByteArray?,
        sps: ByteArray?,
        pps: ByteArray?
    ): ByteArray {
        val parsed = parseAccessUnit(frame)
        val normalized = to4ByteStartCode(frame)
        if (parsed.hasVps && parsed.hasSps && parsed.hasPps) return normalized
        if (vps == null || sps == null || pps == null) return normalized
        val out = ByteArrayOutputStream(vps.size + sps.size + pps.size + normalized.size + 12)
        if (!parsed.hasVps) out.write(to4ByteStartCode(vps))
        if (!parsed.hasSps) out.write(to4ByteStartCode(sps))
        if (!parsed.hasPps) out.write(to4ByteStartCode(pps))
        out.write(normalized)
        return out.toByteArray()
    }

    fun parseSpsDimensions(spsNal: ByteArray): HevcSpsParser.SpsDimensions? {
        if (spsNal.size < 6) return null
        val scLen = startCodeLengthAt(spsNal, 0)
        if (scLen == 0 || scLen >= spsNal.size) return null
        if (nalTypeOfByte(spsNal[scLen]) != NAL_SPS) return null
        return runCatching { HevcSpsParser.parseDimensionsFromAnnexBNal(spsNal) }.getOrNull()
    }
}
