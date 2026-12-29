package com.example.core.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.TraceTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.sqrt

data class LiveAudioStats(
    val unmuted: Boolean = false,
    val decodedPackets: Long = 0L,
    val pcmBytes: Long = 0L,
    val lastRms: Int = 0,
    val underrunCount: Int = 0
)

/**
 * Backward-compatible facade delegating to canonical [com.example.core.stream.OpusHeaderBuilder].
 */
object OpusHeaderBuilder {
    const val SAMPLE_RATE_HZ = com.example.core.stream.OpusHeaderBuilder.SAMPLE_RATE_HZ
    const val CHANNELS = com.example.core.stream.OpusHeaderBuilder.CHANNELS
    const val PRE_SKIP_SAMPLES = com.example.core.stream.OpusHeaderBuilder.PRE_SKIP_SAMPLES
    const val PRE_SKIP_NS = com.example.core.stream.OpusHeaderBuilder.PRE_SKIP_NS
    const val SEEK_PRE_ROLL_NS = com.example.core.stream.OpusHeaderBuilder.SEEK_PRE_ROLL_NS

    fun buildOpusHead19(
        channels: Int = CHANNELS,
        sampleRateHz: Int = SAMPLE_RATE_HZ,
        preSkip: Int = PRE_SKIP_SAMPLES
    ): ByteArray = com.example.core.stream.OpusHeaderBuilder.buildOpusHead19(channels, sampleRateHz, preSkip)

    fun buildLongLe8(value: Long): ByteArray =
        com.example.core.stream.OpusHeaderBuilder.buildLongLe8(value)

    fun computePcm16Rms(pcmBytes: ByteArray, length: Int = pcmBytes.size): Int =
        com.example.core.stream.OpusHeaderBuilder.computePcm16Rms(pcmBytes, length)
}

/**
 * Single-threaded actor decoding live 16 kHz mono Opus (MISS codec=1032, 40 ms frames)
 * into `AudioTrack.MODE_STREAM` PCM16 independently from the half-duplex PTT speaker path.
 */
class LiveOpusAudioPlayer(
    private val scope: CoroutineScope,
    private val label: String,
    private val onStatsUpdate: (LiveAudioStats) -> Unit = {}
) {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
            runnable.run()
        }, "opus-dec-$label").apply { isDaemon = true }
    }
    private val audioDispatcher = executor.asCoroutineDispatcher()
    private val cmdChannel = Channel<Cmd>(capacity = 96, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val _stats = MutableStateFlow(LiveAudioStats())
    val stats: StateFlow<LiveAudioStats> = _stats.asStateFlow()

    // Owned exclusively by the actor thread
    private var decoder: MediaCodec? = null
    private var audioTrack: AudioTrack? = null
    @Volatile private var isUnmuted = false
    private var incomingPackets = 0L
    private var decodedPackets = 0L
    private var totalPcmBytes = 0L
    private var lastRms = 0
    private var lastClippedPct = 0f
    private var lastUnderrunCount = 0
    private var lastPeriodicLogMs = 0L
    private var unmuteStartedAtMs = 0L
    private var unmuteVerified = false
    private var unmuteVerifyJob: Job? = null
    private var trackSampleRate = OpusHeaderBuilder.SAMPLE_RATE_HZ
    private var trackChannelCount = OpusHeaderBuilder.CHANNELS
    private var trackPcmEncoding = AudioFormat.ENCODING_PCM_16BIT
    private var preBufferThresholdBytes = PREBUFFER_BYTES_160MS
    private var pcmScratch = ByteArray(8192)
    private val preBufferPcm = ArrayDeque<ByteArray>()
    private var preBufferBytes = 0
    private var playbackStarted = false

    private sealed class Cmd {
        data class SetMuted(val muted: Boolean) : Cmd()
        data class FeedOpus(val data: ByteArray, val ptsUs: Long, val codecId: Int) : Cmd()
        data object VerifyUnmuteTick : Cmd()
        data object Release : Cmd()
    }

    init {
        scope.launch(audioDispatcher) {
            for (cmd in cmdChannel) {
                try {
                    handle(cmd)
                } catch (t: Throwable) {
                    ConnectionTraceLog.warn(TraceTag.MEDIA, "Audio[$label]: actor error — ${t.message}")
                }
            }
        }
    }

    fun setMuted(muted: Boolean) {
        cmdChannel.trySend(Cmd.SetMuted(muted))
    }

    fun feedOpusFrame(data: ByteArray, ptsUs: Long, codecId: Int = 1032) {
        if (!isUnmuted || data.isEmpty()) return
        cmdChannel.trySend(Cmd.FeedOpus(data, ptsUs, codecId))
    }

    fun release() {
        cmdChannel.trySend(Cmd.Release)
    }

    fun close() {
        cmdChannel.trySend(Cmd.Release)
        cmdChannel.close()
        runCatching { executor.shutdown() }
    }

    private fun handle(cmd: Cmd) {
        when (cmd) {
            is Cmd.SetMuted -> handleSetMuted(cmd.muted)
            is Cmd.FeedOpus -> handleFeedOpus(cmd.data, cmd.ptsUs, cmd.codecId)
            is Cmd.VerifyUnmuteTick -> handleVerifyUnmuteTick()
            is Cmd.Release -> releaseInternal()
        }
    }

    private fun handleSetMuted(muted: Boolean) {
        isUnmuted = !muted
        unmuteVerifyJob?.cancel()
        unmuteVerifyJob = null

        if (muted) {
            runCatching { audioTrack?.setVolume(0f) }
            runCatching { audioTrack?.pause() }
            runCatching { audioTrack?.flush() }
            preBufferPcm.clear()
            preBufferBytes = 0
            playbackStarted = false
            unmuteVerified = false
            emitStats()
            ConnectionTraceLog.info(TraceTag.MEDIA, "Audio[$label]: muted (local AudioTrack paused)")
        } else {
            ensurePipelineStarted()
            incomingPackets = 0L
            decodedPackets = 0L
            totalPcmBytes = 0L
            lastRms = 0
            lastClippedPct = 0f
            preBufferPcm.clear()
            preBufferBytes = 0
            playbackStarted = false
            unmuteStartedAtMs = System.currentTimeMillis()
            lastPeriodicLogMs = unmuteStartedAtMs
            unmuteVerified = false
            runCatching {
                audioTrack?.setVolume(1f)
            }
            unmuteVerifyJob = scope.launch(Dispatchers.Default) {
                delay(3_200L)
                cmdChannel.trySend(Cmd.VerifyUnmuteTick)
            }
            emitStats()
            ConnectionTraceLog.info(TraceTag.MEDIA, "Audio[$label]: unmuted (pre-buffering 160ms Opus before play)")
        }
    }

    private fun handleFeedOpus(data: ByteArray, ptsUs: Long, codecId: Int) {
        // Keep decoder & AudioTrack lazily initialized only when audio arrives & unmuted
        if (!isUnmuted) return
        ensurePipelineStarted()
        val dec = decoder ?: return
        var track = audioTrack ?: return

        incomingPackets++
        if (incomingPackets <= 5L) {
            val headLen = minOf(12, data.size)
            val headHex = data.copyOf(headLen).joinToString("") { "%02x".format(it) }
            ConnectionTraceLog.info(
                TraceTag.MEDIA,
                "[AUDIO_DBG] $label: rx pkt#=$incomingPackets codec=$codecId len=${data.size} headHex=$headHex"
            )
        }

        try {
            val inIdx = dec.dequeueInputBuffer(5_000L)
            if (inIdx >= 0) {
                val inBuf = dec.getInputBuffer(inIdx)
                if (inBuf != null) {
                    inBuf.clear()
                    val len = minOf(data.size, inBuf.remaining())
                    inBuf.put(data, 0, len)
                    dec.queueInputBuffer(inIdx, 0, len, ptsUs, 0)
                }
            }

            val info = MediaCodec.BufferInfo()
            var drained = 0
            while (drained < 12) {
                val outIdx = dec.dequeueOutputBuffer(info, 0L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = dec.outputFormat
                        val outRate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        } else trackSampleRate
                        val outCh = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        } else trackChannelCount
                        val outEnc = if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        } else AudioFormat.ENCODING_PCM_16BIT
                        ConnectionTraceLog.info(
                            TraceTag.MEDIA,
                            "[AUDIO_DBG] $label: outFormat rate=$outRate ch=$outCh enc=$outEnc"
                        )
                        if (outRate != trackSampleRate || outCh != trackChannelCount || outEnc != trackPcmEncoding) {
                            rebuildAudioTrack(outRate, outCh, outEnc)
                            track = audioTrack ?: return
                        }
                        continue
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                    outIdx < 0 -> break
                }

                val outBuf = dec.getOutputBuffer(outIdx)
                if (outBuf != null && info.size > 0) {
                    val safeOffset = info.offset.coerceIn(0, outBuf.capacity())
                    val safeLimit = (info.offset + info.size).coerceIn(safeOffset, outBuf.capacity())
                    val sliceLen = safeLimit - safeOffset
                    if (sliceLen > 0) {
                        outBuf.position(safeOffset)
                        outBuf.limit(safeLimit)
                        if (pcmScratch.size < sliceLen) {
                            pcmScratch = ByteArray(sliceLen)
                        }
                        outBuf.get(pcmScratch, 0, sliceLen)
                        val written = if (isUnmuted) {
                            if (!playbackStarted) {
                                // 160 ms jitter pre-buffer dynamically scaled to output rate/channels
                                preBufferPcm.addLast(pcmScratch.copyOf(sliceLen))
                                preBufferBytes += sliceLen
                                if (preBufferBytes >= preBufferThresholdBytes) {
                                    var flushed = 0
                                    while (preBufferPcm.isNotEmpty()) {
                                        val chunk = preBufferPcm.removeFirst()
                                        val w = runCatching {
                                            track.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
                                        }.getOrDefault(0)
                                        if (w > 0) flushed += w
                                    }
                                    preBufferBytes = 0
                                    runCatching { track.play() }
                                    playbackStarted = true
                                    flushed
                                } else {
                                    sliceLen
                                }
                            } else {
                                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                    runCatching { track.play() }
                                }
                                runCatching {
                                    track.write(pcmScratch, 0, sliceLen, AudioTrack.WRITE_BLOCKING)
                                }.getOrDefault(0)
                            }
                        } else 0
                        val effectiveBytes = if (written > 0) written else sliceLen
                        totalPcmBytes += effectiveBytes.toLong()
                        decodedPackets++
                        lastRms = OpusHeaderBuilder.computePcm16Rms(pcmScratch, sliceLen)
                        lastClippedPct = computePcm16ClippedPct(pcmScratch, sliceLen)
                        lastUnderrunCount = runCatching { track.underrunCount }.getOrDefault(lastUnderrunCount)

                        if (!unmuteVerified && playbackStarted && totalPcmBytes > 0L) {
                            unmuteVerified = true
                            unmuteVerifyJob?.cancel()
                            unmuteVerifyJob = null
                            val elapsed = (System.currentTimeMillis() - unmuteStartedAtMs).coerceAtLeast(1L)
                            ConnectionTraceLog.verifyOk(
                                label,
                                "Unmute audio",
                                "decoded pkts=$decodedPackets pcmBytes=$totalPcmBytes rate=${trackSampleRate}Hz rms=$lastRms underruns=$lastUnderrunCount",
                                elapsed
                            )
                        }
                    }
                }
                dec.releaseOutputBuffer(outIdx, false)
                drained++
            }

            val now = System.currentTimeMillis()
            if (isUnmuted && now - lastPeriodicLogMs >= 5_000L) {
                lastPeriodicLogMs = now
                lastUnderrunCount = runCatching { track.underrunCount }.getOrDefault(lastUnderrunCount)
                val normRms = (lastRms.toFloat() / 32768f).coerceIn(0f, 1f)
                ConnectionTraceLog.info(
                    TraceTag.MEDIA,
                    "[AUDIO_DBG] $label: pkts=$incomingPackets decodedFrames=$decodedPackets underruns=$lastUnderrunCount rms=${"%.3f".format(normRms)} clippedPct=${"%.1f".format(lastClippedPct)}%"
                )
                emitStats()
            }
        } catch (t: Throwable) {
            ConnectionTraceLog.warn(TraceTag.MEDIA, "Audio[$label]: Opus decode error (${t.javaClass.simpleName}: ${t.message}); resetting")
            releaseInternal()
        }
    }

    private fun computePcm16ClippedPct(pcmBytes: ByteArray, length: Int): Float {
        if (length < 2) return 0f
        var totalSamples = 0
        var clipped = 0
        var i = 0
        while (i + 1 < length) {
            val lo = pcmBytes[i].toInt() and 0xFF
            val hi = pcmBytes[i + 1].toInt()
            val sample = (hi shl 8) or lo
            totalSamples++
            if (sample >= 32760 || sample <= -32760) clipped++
            i += 2
        }
        return if (totalSamples == 0) 0f else (clipped * 100f) / totalSamples.toFloat()
    }

    private fun handleVerifyUnmuteTick() {
        if (isUnmuted && !unmuteVerified) {
            val elapsed = (System.currentTimeMillis() - unmuteStartedAtMs).coerceAtLeast(1L)
            ConnectionTraceLog.verifyTimeout(
                label,
                "Unmute audio",
                "0 non-zero PCM bytes decoded (rxPkts=$incomingPackets decodedFrames=$decodedPackets rate=${trackSampleRate}Hz)",
                elapsed
            )
        }
    }

    private fun ensurePipelineStarted() {
        if (decoder != null && audioTrack != null) return
        if (decoder == null) {
            runCatching {
                val format = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_OPUS,
                    OpusHeaderBuilder.SAMPLE_RATE_HZ,
                    OpusHeaderBuilder.CHANNELS
                ).apply {
                    setByteBuffer("csd-0", ByteBuffer.wrap(OpusHeaderBuilder.buildOpusHead19()))
                    setByteBuffer("csd-1", ByteBuffer.wrap(OpusHeaderBuilder.buildLongLe8(OpusHeaderBuilder.PRE_SKIP_NS)))
                    setByteBuffer("csd-2", ByteBuffer.wrap(OpusHeaderBuilder.buildLongLe8(OpusHeaderBuilder.SEEK_PRE_ROLL_NS)))
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096)
                }
                val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                codec.configure(format, null, null, 0)
                codec.start()
                decoder = codec
                ConnectionTraceLog.ok(
                    TraceTag.MEDIA,
                    "Audio[$label]: Opus decoder ready (16kHz mono, csd-0=19B OpusHead, csd-2=80ms)"
                )
            }.onFailure { err ->
                ConnectionTraceLog.error(TraceTag.MEDIA, "Audio[$label]: failed to init Opus decoder", err)
            }
        }
        if (audioTrack == null) {
            rebuildAudioTrack(trackSampleRate, trackChannelCount, trackPcmEncoding)
        }
    }

    private fun rebuildAudioTrack(sampleRateHz: Int, channelCount: Int, pcmEncoding: Int) {
        val safeRate = sampleRateHz.coerceIn(8_000, 96_000)
        val safeCh = if (channelCount >= 2) 2 else 1
        val channelMask = if (safeCh == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val safeEnc = when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> AudioFormat.ENCODING_PCM_FLOAT
            AudioFormat.ENCODING_PCM_8BIT -> AudioFormat.ENCODING_PCM_8BIT
            else -> AudioFormat.ENCODING_PCM_16BIT
        }
        val bytesPerSample = when (safeEnc) {
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            AudioFormat.ENCODING_PCM_8BIT -> 1
            else -> 2
        }
        runCatching { audioTrack?.pause() }
        runCatching { audioTrack?.flush() }
        runCatching { audioTrack?.release() }
        audioTrack = null
        preBufferPcm.clear()
        preBufferBytes = 0
        playbackStarted = false

        trackSampleRate = safeRate
        trackChannelCount = safeCh
        trackPcmEncoding = safeEnc
        val bytesPerMs = (safeRate * safeCh * bytesPerSample) / 1000
        preBufferThresholdBytes = (bytesPerMs * 160).coerceAtLeast(PREBUFFER_BYTES_160MS)
        val targetBufferBytes = maxOf(bytesPerMs * 320, BUFFER_BYTES_320MS)

        runCatching {
            val minBuf = AudioTrack.getMinBufferSize(safeRate, channelMask, safeEnc)
                .coerceAtLeast(bytesPerMs * 100)
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(safeRate)
                        .setEncoding(safeEnc)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 4, targetBufferBytes))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track.setVolume(if (isUnmuted) 1f else 0f)
            audioTrack = track
        }.onFailure { err ->
            ConnectionTraceLog.error(TraceTag.MEDIA, "Audio[$label]: failed to init AudioTrack (${safeRate}Hz ch=$safeCh enc=$safeEnc)", err)
        }
    }

    private fun releaseInternal() {
        unmuteVerifyJob?.cancel()
        unmuteVerifyJob = null
        preBufferPcm.clear()
        preBufferBytes = 0
        playbackStarted = false
        runCatching { decoder?.stop() }
        runCatching { decoder?.release() }
        decoder = null
        runCatching { audioTrack?.pause() }
        runCatching { audioTrack?.flush() }
        runCatching { audioTrack?.release() }
        audioTrack = null
        emitStats()
    }

    private fun emitStats() {
        val next = LiveAudioStats(
            unmuted = isUnmuted,
            decodedPackets = decodedPackets,
            pcmBytes = totalPcmBytes,
            lastRms = lastRms,
            underrunCount = lastUnderrunCount
        )
        _stats.value = next
        onStatsUpdate(next)
    }

    companion object {
        // 16 kHz mono PCM16 = 32 bytes/ms -> 160 ms = 5,120 B; 320 ms = 10,240 B
        const val PREBUFFER_BYTES_160MS = 5_120
        const val BUFFER_BYTES_320MS = 10_240
    }
}
