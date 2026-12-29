package com.example.core.protocol

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure-Kotlin RDT channel 1 wire framing & audit helpers for Xiaomi MJSXJ18CM
 * (`chuangmi.camera.029b06`, firmware `5.1.6_0500`, MISS `3.2.7.0`).
 *
 * Verified hardware format:
 * - Request: `[LE32 commandId][LE32 bodyLen][body (<=1024B)]`
 * - Response header (12B): `[LE32 commandId][LE32 payloadLength][LE32 status]`
 * - RDT 6: empty body -> 8-byte records `[LE32 startSec][LE32 opaque]`
 * - RDT 5: 4-byte LE `startSec` -> 640x360 JPEG (`FF D8 .. FF D9`); oldest may return len=0, status=0
 * - RDT 1: 4-byte LE `startSec` -> ~60-63s MP4 (`2304x1296` HEVC + 16 kHz mono Opus)
 */
object RdtProtocol {
    const val MAX_REQUEST_BODY_BYTES = 1024
    const val MAX_PLAINTEXT_CHUNK_BYTES = 2048
    const val RESPONSE_HEADER_SIZE = 12
    const val RDT6_RECORD_STRIDE = 8
    const val DEFAULT_GAP_THRESHOLD_SEC = 90L
    const val MAX_THUMBNAIL_BYTES = 2 shl 20      // 2 MiB safety cap for 640x360 JPEG
    const val MAX_CLIP_BYTES = 64 shl 20          // 64 MiB safety cap for ~63s 2K MP4

    // Reasonable Unix timestamp bounds (2020-01-01 to 2040-01-01)
    private const val MIN_VALID_EPOCH_SEC = 1_577_836_800L
    private const val MAX_VALID_EPOCH_SEC = 2_208_988_800L

    private val IST_ZONE: TimeZone = TimeZone.getTimeZone("Asia/Kolkata")

    data class RdtResponseHeader(
        val commandId: Int,
        val payloadLength: Int,
        val status: Int
    )

    data class RdtTimelineRecord(
        val startSec: Long,
        val opaque: Int
    )

    data class DetectedGap(
        val prevStartSec: Long,
        val nextStartSec: Long,
        val gapDurationSec: Long,
        val dateKey: String
    )

    data class Mp4AuditReport(
        val isValidMp4: Boolean,
        val isFaststart: Boolean,
        val moovOffset: Long,
        val mdatOffset: Long,
        val moovSize: Long,
        val codecTag: String, // "hvc1", "hev1", or "unknown"
        val boxOrder: List<String>
    )

    sealed class RdtBinaryResult {
        data class Data(val bytes: ByteArray, val status: Int, val elapsedMs: Long) : RdtBinaryResult()
        data class EmptyEntry(val commandId: Int, val status: Int, val elapsedMs: Long) : RdtBinaryResult()
    }

    data class RdtClipDownloadResult(
        val isEmptyEntry: Boolean,
        val status: Int,
        val bytesWritten: Long,
        val sha256Hex: String,
        val elapsedMs: Long,
        val throughputMbps: Float,
        val avgChunkRttMs: Float,
        val cooldownCount: Int
    )

    /**
     * Serializes the exact 4-byte little-endian uint32 timestamp body required by RDT 1 and RDT 5.
     */
    fun encodeTimestampBody(rdtStartSec: Long): ByteArray {
        require(rdtStartSec in 1L..0xFFFFFFFFL) {
            "Invalid rdt_start_sec=$rdtStartSec (must be non-zero unsigned 32-bit Unix seconds)"
        }
        val body = ByteArray(4)
        MissWireCodec.putLe32(body, 0, rdtStartSec.toInt())
        return body
    }

    /**
     * Builds the encrypted-ready RDT channel 1 request: `[LE32 cmd][LE32 bodyLen][body]`.
     */
    fun buildRequestFrame(commandId: Int, body: ByteArray = ByteArray(0)): ByteArray {
        RdtAllowlist.requireAllowed(commandId)
        require(body.size <= MAX_REQUEST_BODY_BYTES) {
            "RDT body exceeds $MAX_REQUEST_BODY_BYTES bytes (got ${body.size})"
        }
        if (commandId == RdtAllowlist.RDT_MP4_CLIP || commandId == RdtAllowlist.RDT_JPEG_THUMB_640X360) {
            require(body.size == 4 && MissWireCodec.readLe32(body, 0) != 0) {
                "RDT $commandId requires a non-zero 4-byte LE uint32 rdt_start_sec"
            }
        }
        val req = ByteArray(8 + body.size)
        MissWireCodec.putLe32(req, 0, commandId)
        MissWireCodec.putLe32(req, 4, body.size)
        if (body.isNotEmpty()) System.arraycopy(body, 0, req, 8, body.size)
        return req
    }

    fun parseHeader12(bytes: ByteArray): RdtResponseHeader {
        require(bytes.size >= RESPONSE_HEADER_SIZE) {
            "RDT response header too short (${bytes.size}B < $RESPONSE_HEADER_SIZE)"
        }
        return RdtResponseHeader(
            commandId = MissWireCodec.readLe32(bytes, 0),
            payloadLength = MissWireCodec.readLe32(bytes, 4),
            status = MissWireCodec.readLe32(bytes, 8)
        )
    }

    /**
     * Parses RDT 6 response payload using the verified 8-byte record stride:
     * first 4 bytes = LE uint32 Unix start timestamp in seconds, next 4 bytes = opaque.
     */
    fun parseRdt6Timeline(payload: ByteArray): List<RdtTimelineRecord> {
        if (payload.isEmpty()) return emptyList()
        val count = payload.size / RDT6_RECORD_STRIDE
        val records = ArrayList<RdtTimelineRecord>(count)
        var i = 0
        while (i + RDT6_RECORD_STRIDE <= payload.size) {
            val startSec = MissWireCodec.readLe32(payload, i).toLong() and 0xFFFFFFFFL
            val opaque = MissWireCodec.readLe32(payload, i + 4)
            if (startSec in MIN_VALID_EPOCH_SEC..MAX_VALID_EPOCH_SEC) {
                records.add(RdtTimelineRecord(startSec = startSec, opaque = opaque))
            }
            i += RDT6_RECORD_STRIDE
        }
        return records.distinctBy { it.startSec }.sortedBy { it.startSec }
    }

    /**
     * Detects power-cut / missing footage spans whenever `next - prev > thresholdSec` (default 90s).
     */
    fun detectMissingGaps(
        records: List<RdtTimelineRecord>,
        thresholdSec: Long = DEFAULT_GAP_THRESHOLD_SEC
    ): List<DetectedGap> {
        if (records.size < 2) return emptyList()
        val sorted = records.sortedBy { it.startSec }
        val gaps = mutableListOf<DetectedGap>()
        for (i in 0 until sorted.lastIndex) {
            val prev = sorted[i].startSec
            val next = sorted[i + 1].startSec
            val delta = next - prev
            if (delta > thresholdSec) {
                gaps.add(
                    DetectedGap(
                        prevStartSec = prev,
                        nextStartSec = next,
                        gapDurationSec = delta,
                        dateKey = formatIstDate(prev)
                    )
                )
            }
        }
        return gaps
    }

    /**
     * Validates standard JPEG SOI (`FF D8`) and EOI (`FF D9`) markers.
     */
    fun isValidJpeg(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val soi = (bytes[0].toInt() and 0xFF) == 0xFF && (bytes[1].toInt() and 0xFF) == 0xD8
        // Trim any trailing zero padding emitted by older firmware builds
        var last = bytes.lastIndex
        while (last > 2 && bytes[last] == 0.toByte()) last--
        val eoi = last >= 3 && (bytes[last - 1].toInt() and 0xFF) == 0xFF && (bytes[last].toInt() and 0xFF) == 0xD9
        return soi && eoi
    }

    /**
     * Pure-Kotlin ISO BMFF box inspector streaming from disk (zero multi-MB heap allocation).
     * Reports top-level `boxOrder`, `moov` vs `mdat` faststart status, and HEVC sample entry (`hvc1` vs `hev1`).
     */
    fun inspectMp4File(file: File): Mp4AuditReport {
        if (!file.exists() || file.length() < 16L) {
            return Mp4AuditReport(false, false, -1L, -1L, 0L, "unknown", emptyList())
        }
        return RandomAccessFile(file, "r").use { raf ->
            val fileLen = raf.length()
            var offset = 0L
            val boxOrder = mutableListOf<String>()
            var hasFtyp = false
            var moovOffset = -1L
            var moovSize = 0L
            var mdatOffset = -1L
            val headerBuf = ByteArray(16)

            while (offset + 8L <= fileLen && boxOrder.size < 64) {
                raf.seek(offset)
                raf.readFully(headerBuf, 0, 8)
                var size = ByteBuffer.wrap(headerBuf, 0, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                val type = String(headerBuf, 4, 4, Charsets.US_ASCII)
                var headerSize = 8L
                if (size == 1L) {
                    if (offset + 16L > fileLen) break
                    raf.readFully(headerBuf, 8, 8)
                    size = ByteBuffer.wrap(headerBuf, 8, 8).order(ByteOrder.BIG_ENDIAN).long
                    headerSize = 16L
                } else if (size == 0L) {
                    size = fileLen - offset
                }
                if (size < headerSize || offset + size > fileLen) break
                boxOrder.add(type)
                when (type) {
                    "ftyp" -> hasFtyp = true
                    "moov" -> if (moovOffset < 0L) {
                        moovOffset = offset
                        moovSize = size
                    }
                    "mdat" -> if (mdatOffset < 0L) mdatOffset = offset
                }
                offset += size
            }

            val codecTag = if (moovOffset >= 0L && moovSize in 8L..(8L shl 20)) {
                val moovBytes = ByteArray(moovSize.toInt())
                raf.seek(moovOffset)
                raf.readFully(moovBytes)
                detectHevcCodecTagInMoov(moovBytes)
            } else {
                "unknown"
            }

            val valid = hasFtyp && moovOffset >= 0L && mdatOffset >= 0L
            Mp4AuditReport(
                isValidMp4 = valid,
                isFaststart = valid && moovOffset < mdatOffset,
                moovOffset = moovOffset,
                mdatOffset = mdatOffset,
                moovSize = moovSize,
                codecTag = codecTag,
                boxOrder = boxOrder
            )
        }
    }

    internal fun detectHevcCodecTagInMoov(moov: ByteArray): String {
        val hvc1 = byteArrayOf('h'.code.toByte(), 'v'.code.toByte(), 'c'.code.toByte(), '1'.code.toByte())
        val hev1 = byteArrayOf('h'.code.toByte(), 'e'.code.toByte(), 'v'.code.toByte(), '1'.code.toByte())
        if (containsAsciiTag(moov, hvc1)) return "hvc1"
        if (containsAsciiTag(moov, hev1)) return "hev1"
        return "unknown"
    }

    private fun containsAsciiTag(haystack: ByteArray, needle: ByteArray): Boolean {
        if (haystack.size < needle.size) return false
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    fun formatIstDate(epochSec: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = IST_ZONE }
        return fmt.format(Date(epochSec * 1000L))
    }

    fun formatIstTime(epochSec: Long): String {
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.US).apply { timeZone = IST_ZONE }
        return fmt.format(Date(epochSec * 1000L))
    }

    fun formatIstHourMinute(epochSec: Long): String {
        val fmt = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = IST_ZONE }
        return fmt.format(Date(epochSec * 1000L))
    }

    fun formatIstHour(epochSec: Long): Int {
        val cal = java.util.Calendar.getInstance(IST_ZONE).apply { timeInMillis = epochSec * 1000L }
        return cal.get(java.util.Calendar.HOUR_OF_DAY)
    }

    fun buildTelegramDeepLink(chatId: String?, threadId: Long?, messageId: Long?): String? {
        if (chatId.isNullOrBlank() || messageId == null || messageId <= 0L) return null
        val normalizedChat = chatId.trim().removePrefix("-100").removePrefix("-")
        if (normalizedChat.isBlank()) return null
        return if (threadId != null && threadId > 0L) {
            "https://t.me/c/$normalizedChat/$threadId/$messageId"
        } else {
            "https://t.me/c/$normalizedChat/$messageId"
        }
    }

    fun formatGapDurationShort(gapSec: Long): String {
        val mins = (gapSec / 60L).coerceAtLeast(1L)
        return if (mins >= 60L) {
            val h = mins / 60L
            val m = mins % 60L
            if (m == 0L) "${h}h gap" else "${h}h ${m}m gap"
        } else {
            "${mins}m gap"
        }
    }
}
