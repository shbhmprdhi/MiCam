package com.example.core.labs

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure Kotlin binary ISO BMFF MP4 box inspector for RDT 1 downloaded clips.
 * Streams headers only via RandomAccessFile so large clips use virtually zero heap.
 */
object IsoBmffInspector {

    data class BoxInfo(
        val type: String,
        val offset: Long,
        val size: Long,
        val headerSize: Int
    )

    data class InspectionResult(
        val isValidMp4: Boolean,
        val hasFtyp: Boolean,
        val hasMoov: Boolean,
        val hasMdat: Boolean,
        val isFaststart: Boolean,
        val moovOffset: Long,
        val mdatOffset: Long,
        val videoCodecTag: String, // "hvc1", "hev1", "avc1", or "unknown"
        val hasOpusAudio: Boolean,
        val audioCodecTag: String, // "Opus", "mp4a", "alaw", or "none"
        val topLevelBoxes: List<String>,
        val fileSizeBytes: Long,
        val error: String? = null
    )

    fun inspectFile(file: File): InspectionResult {
        if (!file.exists() || file.length() < 16L) {
            return InspectionResult(
                isValidMp4 = false,
                hasFtyp = false,
                hasMoov = false,
                hasMdat = false,
                isFaststart = false,
                moovOffset = -1L,
                mdatOffset = -1L,
                videoCodecTag = "unknown",
                hasOpusAudio = false,
                audioCodecTag = "none",
                topLevelBoxes = emptyList(),
                fileSizeBytes = file.length(),
                error = "File missing or smaller than 16 bytes"
            )
        }
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val fileSize = raf.length()
                val topBoxes = mutableListOf<BoxInfo>()
                var pos = 0L
                val hdr8 = ByteArray(8)
                val hdrExt = ByteArray(8)

                while (pos + 8L <= fileSize && topBoxes.size < 64) {
                    raf.seek(pos)
                    raf.readFully(hdr8)
                    val bb = ByteBuffer.wrap(hdr8).order(ByteOrder.BIG_ENDIAN)
                    var size = bb.int.toLong() and 0xFFFFFFFFL
                    val type = String(hdr8, 4, 4, Charsets.US_ASCII)
                    var headerSize = 8
                    if (size == 1L) {
                        if (pos + 16L > fileSize) break
                        raf.readFully(hdrExt)
                        size = ByteBuffer.wrap(hdrExt).order(ByteOrder.BIG_ENDIAN).long
                        headerSize = 16
                    } else if (size == 0L) {
                        size = fileSize - pos
                    }
                    if (size < headerSize || pos + size > fileSize) break
                    topBoxes.add(BoxInfo(type, pos, size, headerSize))
                    pos += size
                }

                val hasFtyp = topBoxes.any { it.type == "ftyp" }
                val moovBox = topBoxes.firstOrNull { it.type == "moov" }
                val mdatBox = topBoxes.firstOrNull { it.type == "mdat" }
                val hasMoov = moovBox != null
                val hasMdat = mdatBox != null
                val isFaststart = hasFtyp && hasMoov && hasMdat && moovBox!!.offset < mdatBox!!.offset

                var videoTag = "unknown"
                var audioTag = "none"
                var hasOpus = false

                // Inspect moov bytes (capped to 4 MiB for safety)
                if (moovBox != null && moovBox.size in 16L..(4L * 1024L * 1024L)) {
                    val moovData = ByteArray(moovBox.size.toInt())
                    raf.seek(moovBox.offset)
                    raf.readFully(moovData)
                    val parsed = scanMoovForCodecs(moovData)
                    videoTag = parsed.first
                    audioTag = parsed.second
                    hasOpus = parsed.third
                }

                InspectionResult(
                    isValidMp4 = hasFtyp && hasMoov && hasMdat,
                    hasFtyp = hasFtyp,
                    hasMoov = hasMoov,
                    hasMdat = hasMdat,
                    isFaststart = isFaststart,
                    moovOffset = moovBox?.offset ?: -1L,
                    mdatOffset = mdatBox?.offset ?: -1L,
                    videoCodecTag = videoTag,
                    hasOpusAudio = hasOpus,
                    audioCodecTag = audioTag,
                    topLevelBoxes = topBoxes.map { it.type },
                    fileSizeBytes = fileSize
                )
            }
        }.getOrElse { err ->
            InspectionResult(
                isValidMp4 = false,
                hasFtyp = false,
                hasMoov = false,
                hasMdat = false,
                isFaststart = false,
                moovOffset = -1L,
                mdatOffset = -1L,
                videoCodecTag = "unknown",
                hasOpusAudio = false,
                audioCodecTag = "none",
                topLevelBoxes = emptyList(),
                fileSizeBytes = file.length(),
                error = err.message ?: err.javaClass.simpleName
            )
        }
    }

    /**
     * Pure JVM byte-array overload (handy for unit tests).
     */
    fun inspectBytes(data: ByteArray): InspectionResult {
        val temp = File.createTempFile("iso_inspect_", ".mp4")
        return try {
            temp.writeBytes(data)
            inspectFile(temp)
        } finally {
            runCatching { temp.delete() }
        }
    }

    private fun scanMoovForCodecs(moov: ByteArray): Triple<String, String, Boolean> {
        var videoTag = "unknown"
        var audioTag = "none"
        var hasOpus = false

        fun walk(start: Int, end: Int) {
            var p = start
            while (p + 8 <= end) {
                val size = (ByteBuffer.wrap(moov, p, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL).toInt()
                if (size < 8 || p + size > end) break
                val type = String(moov, p + 4, 4, Charsets.US_ASCII)
                when (type) {
                    "moov", "trak", "mdia", "minf", "stbl" -> walk(p + 8, p + size)
                    "stsd" -> {
                        // stsd: 4B version/flags + 4B entryCount, then sample entry boxes
                        if (p + 16 <= end) {
                            walkStsdEntries(moov, p + 16, p + size) { entryType ->
                                when (entryType) {
                                    "hvc1", "hev1", "avc1", "avc3" -> if (videoTag == "unknown") videoTag = entryType
                                    "Opus" -> {
                                        hasOpus = true
                                        audioTag = "Opus"
                                    }
                                    "mp4a", "alaw", "ulaw", "sowt" -> if (audioTag == "none") audioTag = entryType
                                }
                            }
                        }
                    }
                    "dOps" -> {
                        hasOpus = true
                        if (audioTag == "none") audioTag = "Opus"
                    }
                }
                p += size
            }
        }

        if (moov.size > 8) walk(8, moov.size)
        // Secondary byte signature safety check for dOps/Opus inside nested sample descriptions
        if (!hasOpus && containsAsciiTag(moov, "dOps")) {
            hasOpus = true
            if (audioTag == "none") audioTag = "Opus"
        }
        return Triple(videoTag, audioTag, hasOpus)
    }

    private fun walkStsdEntries(buf: ByteArray, start: Int, end: Int, onEntry: (String) -> Unit) {
        var p = start
        while (p + 8 <= end) {
            val size = (ByteBuffer.wrap(buf, p, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL).toInt()
            if (size < 8 || p + size > end) break
            val type = String(buf, p + 4, 4, Charsets.US_ASCII)
            onEntry(type)
            p += size
        }
    }

    private fun containsAsciiTag(buf: ByteArray, tag: String): Boolean {
        val tb = tag.toByteArray(Charsets.US_ASCII)
        if (tb.size != 4 || buf.size < 4) return false
        outer@ for (i in 0..buf.size - 4) {
            for (j in 0 until 4) {
                if (buf[i + j] != tb[j]) continue@outer
            }
            return true
        }
        return false
    }
}
