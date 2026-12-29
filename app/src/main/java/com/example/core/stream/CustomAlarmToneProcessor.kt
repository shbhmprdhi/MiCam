package com.example.core.stream

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.PureKotlinCodecs
import com.example.core.protocol.TraceLevel
import com.example.core.protocol.TraceTag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteOrder

data class CustomAlarmToneInfo(
    val fileName: String,
    val durationSec: Float,
    val sizeBytes: Int,
    val filePath: String
)

/**
 * Zero-permission custom alarm tone converter & phone preview player:
 * - Decodes any Android-supported audio URI (`.mp3`, `.wav`, `.m4a`, `.ogg`, `.aac`) via
 *   `MediaExtractor` + `MediaCodec` on `Dispatchers.IO`
 * - Mixes to mono -> smoothly resamples to 8,000 Hz PCM16 -> validates >= 0.5s, caps at 10s
 * - Normalises & hard-limits peak to 75% (-2.5 dBFS) + 20 ms fade-in/out
 * - Encodes to ITU-T G.711 A-law (`PCMA8`, `0x0000 -> 0xD5`, `^ 0x55`)
 * - Caches at `filesDir/alarm_tones/custom_alarm.pcma`
 */
object CustomAlarmToneProcessor {

    private const val DIR_NAME = "alarm_tones"
    private const val FILE_NAME = "custom_alarm.pcma"
    private const val MIN_DURATION_SEC = 0.5f
    private const val MAX_DURATION_SEC = 10f
    private const val TARGET_RATE = AlarmAndToneSynthesizer.SAMPLE_RATE_HZ

    @Volatile private var activePreviewTrack: AudioTrack? = null

    fun getCachedToneFile(context: Context): File =
        File(File(context.filesDir, DIR_NAME), FILE_NAME)

    fun readCachedPcmaBytes(context: Context): ByteArray? {
        val f = getCachedToneFile(context)
        return if (f.exists() && f.length() >= AlarmAndToneSynthesizer.FRAME_SAMPLES) {
            runCatching { f.readBytes() }.getOrNull()
        } else null
    }

    fun removeCustomTone(context: Context) {
        stopPhonePreview()
        runCatching { getCachedToneFile(context).delete() }
    }

    suspend fun importAndConvert(context: Context, uri: Uri): Result<CustomAlarmToneInfo> =
        withContext(Dispatchers.IO) {
            runCatching {
                val displayName = resolveDisplayName(context, uri)
                val (pcmInterleaved, srcRate, srcChannels) = decodeAudioToPcm16(context, uri)
                require(pcmInterleaved.isNotEmpty() && srcRate > 0 && srcChannels > 0) {
                    "Unsupported, corrupted, or empty audio file."
                }

                // 1. Mix channels to mono
                val frameCount = pcmInterleaved.size / srcChannels
                val monoSrc = ShortArray(frameCount)
                for (i in 0 until frameCount) {
                    var sum = 0
                    val base = i * srcChannels
                    for (ch in 0 until srcChannels) {
                        sum += pcmInterleaved[base + ch].toInt()
                    }
                    monoSrc[i] = (sum / srcChannels).coerceIn(-32768, 32767).toShort()
                }

                val durationSecRaw = frameCount.toFloat() / srcRate.toFloat()
                require(durationSecRaw >= MIN_DURATION_SEC) {
                    "Audio clip is too short (${"%.2f".format(durationSecRaw)}s). Pick a clip at least 0.5s long."
                }

                // 2. Smooth linear resample to 8,000 Hz (capped at 10s max)
                val maxOutSamples = (MAX_DURATION_SEC * TARGET_RATE).toInt()
                val targetSamples = ((durationSecRaw * TARGET_RATE).toInt()).coerceIn(
                    (MIN_DURATION_SEC * TARGET_RATE).toInt(),
                    maxOutSamples
                )
                val resampled = ShortArray(targetSamples)
                val step = srcRate.toDouble() / TARGET_RATE.toDouble()
                for (i in 0 until targetSamples) {
                    val pos = i * step
                    val idx0 = pos.toInt().coerceIn(0, monoSrc.lastIndex)
                    val idx1 = (idx0 + 1).coerceIn(0, monoSrc.lastIndex)
                    val frac = pos - idx0
                    val sample = monoSrc[idx0] * (1.0 - frac) + monoSrc[idx1] * frac
                    resampled[i] = sample.toInt().coerceIn(-32768, 32767).toShort()
                }

                // 3. Align cleanly to a multiple of 160 samples (20 ms) BEFORE fade-in/out
                // so no extra silent zero-pad tail sits at loop boundaries.
                val minAlignedSamples = ((MIN_DURATION_SEC * TARGET_RATE).toInt() / 160) * 160
                val alignedLen = ((resampled.size / 160) * 160).coerceAtLeast(minAlignedSamples)
                val alignedSrc = if (alignedLen == resampled.size) resampled else resampled.copyOf(alignedLen)

                // 4. Normalize + hard-limit peaks safely to 75% (-2.5 dBFS) + 20ms fade-in/out, then encode PCMA8
                val aligned = AlarmAndToneSynthesizer.normalizeAndLimitPcm16(alignedSrc)
                val pcmaBytes = PureKotlinCodecs.encodePcm16ToAlaw(aligned)

                val outFile = getCachedToneFile(context).apply { parentFile?.mkdirs() }
                val partFile = File(outFile.parentFile, "$FILE_NAME.part")
                partFile.writeBytes(pcmaBytes)
                if (outFile.exists()) outFile.delete()
                partFile.renameTo(outFile)

                val finalDurSec = (aligned.size.toFloat() / TARGET_RATE.toFloat()).coerceAtMost(MAX_DURATION_SEC)
                ConnectionTraceLog.append(
                    TraceTag.ALARM,
                    TraceLevel.OK,
                    "Converted custom tone $displayName -> 8kHz mono PCMA8 (${pcmaBytes.size} bytes, peakLimited=75%)"
                )
                CustomAlarmToneInfo(
                    fileName = displayName,
                    durationSec = finalDurSec,
                    sizeBytes = pcmaBytes.size,
                    filePath = outFile.absolutePath
                )
            }
        }

    suspend fun previewOnPhone(
        context: Context,
        preset: AlarmPreset,
        durationSec: Int = 3
    ) = withContext(Dispatchers.IO) {
        stopPhonePreview()
        val safeSec = durationSec.coerceIn(1, 5)
        val pcm: ShortArray = if (preset == AlarmPreset.CUSTOM) {
            val bytes = readCachedPcmaBytes(context) ?: return@withContext
            val frames = AlarmAndToneSynthesizer.sliceOrLoopPcmaFrames(bytes, safeSec)
            val flat = ByteArray(frames.size * AlarmAndToneSynthesizer.FRAME_SAMPLES)
            frames.forEachIndexed { idx, f -> System.arraycopy(f, 0, flat, idx * 160, f.size) }
            AlarmAndToneSynthesizer.decodePcmaToPcm16(flat)
        } else {
            AlarmAndToneSynthesizer.generateSecuritySirenPcm(safeSec, preset)
        }

        val byteSize = pcm.size * 2
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(TARGET_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(byteSize.coerceAtLeast(3200))
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        }.getOrNull() ?: return@withContext

        activePreviewTrack = track
        runCatching {
            track.write(pcm, 0, pcm.size)
            track.play()
        }
    }

    fun stopPhonePreview() {
        val t = activePreviewTrack
        activePreviewTrack = null
        if (t != null) {
            runCatching { t.stop() }
            runCatching { t.release() }
        }
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = c.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "custom_tone" } ?: "custom_tone"
    }

    private fun decodeAudioToPcm16(context: Context, uri: Uri): Triple<ShortArray, Int, Int> {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            require(trackIndex >= 0 && format != null) { "No supported audio track found in selected file." }
            extractor.selectTrack(trackIndex)

            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44_100
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val maxSamplesToRead = sampleRate * channels * 12 // cap decoding at ~12s for low memory
            val collected = ArrayList<Short>(minOf(maxSamplesToRead, 200_000))
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val timeoutUs = 10_000L

            while (!outputDone && collected.size < maxSamplesToRead) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(timeoutUs)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val size = extractor.readSampleData(inBuf, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, timeoutUs)
                when {
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val shortBuf = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            val remaining = maxSamplesToRead - collected.size
                            val toRead = minOf(shortBuf.remaining(), remaining)
                            val tmp = ShortArray(toRead)
                            shortBuf.get(tmp)
                            for (s in tmp) collected.add(s)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                }
            }
            return Triple(collected.toShortArray(), sampleRate, channels)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}
