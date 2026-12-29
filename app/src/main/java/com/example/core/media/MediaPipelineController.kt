package com.example.core.media

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.PowerManager
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.Mp4Muxer
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.PureKotlinCodecs
import com.example.core.protocol.TraceTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class PttPipelineState {
    IDLE,
    STARTING,
    TALKING,
    ERROR
}

data class MediaPipelineStatus(
    val thermalStatusLabel: String = "NOMINAL",
    val gopCacheMaxSeconds: Float = 6.5f,
    val gopCachedFrames: Int = 130,
    val incomingAudioFormat: String = "Opus 16 kHz mono",
    val pttActive: Boolean = false,
    val pttState: PttPipelineState = PttPipelineState.IDLE,
    val pttPacketsSent: Long = 0L,
    val pttPacketRatePps: Float = 0f,
    val pttError: String? = null,
    val muxerBackend: String = "Media3 Mp4Muxer"
)

data class CompressedGopFrame(
    val timestampMs: Long,
    val isIdr: Boolean,
    val payloadSizeBytes: Int
)

/**
 * Manages:
 * - PowerManager thermal listener (API 29+)
 * - 6.5s IDR-led compressed GOP ring cache
 * - 16 kHz mono Opus incoming audio format descriptor
 * - Half-duplex PTT: sets AudioManager.MODE_IN_COMMUNICATION BEFORE AudioRecord,
 *   reads 8 kHz mono PCM16 frames -> 160 G.711 A-law bytes every 20 ms
 * - Media3 Mp4Muxer reference for clip packaging
 */
class MediaPipelineController(context: Context) {

    private val appContext = context.applicationContext
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(MediaPipelineStatus())
    val status: StateFlow<MediaPipelineStatus> = _status.asStateFlow()

    val decoderLadder: HevcDecoderLadder by lazy { HevcDecoderLadder(scope, label = "pipeline") }

    private val gopCache = ArrayDeque<CompressedGopFrame>()
    private var pttJob: Job? = null
    private var thermalListener: Any? = null

    fun startMonitoring() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && thermalListener == null) {
            val listener = PowerManager.OnThermalStatusChangedListener { code ->
                val label = when (code) {
                    PowerManager.THERMAL_STATUS_NONE -> "NOMINAL"
                    PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
                    PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
                    PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
                    PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
                    else -> "THROTTLED"
                }
                _status.value = _status.value.copy(thermalStatusLabel = label)
            }
            runCatching {
                powerManager.addThermalStatusListener(appContext.mainExecutor, listener)
                thermalListener = listener
            }
        }
    }

    fun stopMonitoring() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val listener = thermalListener as? PowerManager.OnThermalStatusChangedListener
            if (listener != null) {
                runCatching { powerManager.removeThermalStatusListener(listener) }
                thermalListener = null
            }
        }
        stopPtt()
        decoderLadder.releaseDeterministic()
    }

    fun pushCompressedFrame(timestampMs: Long, isIdr: Boolean, sizeBytes: Int) {
        synchronized(gopCache) {
            if (isIdr && gopCache.size > 12) {
                val cutoff = timestampMs - GOP_WINDOW_MS
                while (gopCache.isNotEmpty() && gopCache.first().timestampMs < cutoff) {
                    gopCache.removeFirst()
                }
            }
            gopCache.addLast(CompressedGopFrame(timestampMs, isIdr, sizeBytes))
            while (gopCache.size > MAX_GOP_FRAMES) {
                gopCache.removeFirst()
            }
            _status.value = _status.value.copy(gopCachedFrames = gopCache.size)
        }
    }

    fun createIncomingOpusFormat(): MediaFormat =
        MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 16_000, 1)

    fun hasRecordAudioPermission(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun startPtt(onAlawFrame: (ByteArray) -> String?, onStopped: () -> Unit = {}): Boolean {
        if (pttJob?.isActive == true) return true
        if (!hasRecordAudioPermission()) {
            _status.value = _status.value.copy(
                pttActive = false,
                pttState = PttPipelineState.ERROR,
                pttError = "Microphone permission required"
            )
            ConnectionTraceLog.warn(TraceTag.MEDIA, "PTT blocked: RECORD_AUDIO permission not granted")
            return false
        }
        // Critical rule: switch AudioManager to MODE_IN_COMMUNICATION BEFORE creating AudioRecord
        runCatching { audioManager.mode = AudioManager.MODE_IN_COMMUNICATION }
        _status.value = _status.value.copy(
            pttActive = true,
            pttState = PttPipelineState.STARTING,
            pttPacketsSent = 0L,
            pttPacketRatePps = 0f,
            pttError = null
        )

        pttJob = scope.launch {
            var recorder: AudioRecord? = null
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    PTT_SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(PTT_SAMPLES_PER_20MS * 8)

                recorder = runCatching {
                    AudioRecord(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        PTT_SAMPLE_RATE_HZ,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf
                    )
                }.getOrNull()

                if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
                    val errMsg = "AudioRecord failed to initialize"
                    ConnectionTraceLog.error(TraceTag.MEDIA, "PTT: $errMsg")
                    _status.value = _status.value.copy(
                        pttActive = false,
                        pttState = PttPipelineState.ERROR,
                        pttError = errMsg
                    )
                    return@launch
                }

                val pcmFrame = ShortArray(PTT_SAMPLES_PER_20MS)
                var sent = 0L
                val startedMs = System.currentTimeMillis()
                var lastLogMs = startedMs

                recorder.startRecording()
                // Prime the capture buffer before reading steady 20ms frames
                var lastErrLogMs = 0L
                val primed = runCatching { recorder.read(pcmFrame, 0, PTT_SAMPLES_PER_20MS) }.getOrDefault(0)
                if (primed > 0) {
                    val txErr = onAlawFrame(PureKotlinCodecs.encodePcm16ToAlaw(pcmFrame, primed))
                    if (txErr != null) {
                        ConnectionTraceLog.warn(TraceTag.MEDIA, "PTT TX prime error: $txErr")
                        lastErrLogMs = System.currentTimeMillis()
                    }
                    sent++
                }
                _status.value = _status.value.copy(
                    pttActive = true,
                    pttState = PttPipelineState.TALKING,
                    pttPacketsSent = sent
                )

                while (isActive) {
                    val read = recorder.read(pcmFrame, 0, PTT_SAMPLES_PER_20MS)
                    if (read > 0) {
                        val alaw = PureKotlinCodecs.encodePcm16ToAlaw(pcmFrame, read)
                        val txErr = onAlawFrame(alaw)
                        val now = System.currentTimeMillis()
                        if (txErr != null && now - lastErrLogMs >= 1_000L) {
                            lastErrLogMs = now
                            ConnectionTraceLog.warn(TraceTag.MEDIA, "PTT TX error: $txErr")
                        }
                        sent++
                        if (sent % 10L == 0L || sent == 1L) {
                            val elapsedSec = ((now - startedMs).coerceAtLeast(1L)) / 1000f
                            val ratePps = sent / elapsedSec
                            _status.value = _status.value.copy(
                                pttPacketsSent = sent,
                                pttPacketRatePps = ratePps
                            )
                        }
                        if (now - lastLogMs >= 2_000L) {
                            lastLogMs = now
                            val elapsedSec = ((now - startedMs).coerceAtLeast(1L)) / 1000f
                            ConnectionTraceLog.info(
                                TraceTag.MEDIA,
                                "PTT TX: pkts=$sent rate=${"%.1f".format(sent / elapsedSec)} pkt/s"
                            )
                        }
                    } else if (read < 0) {
                        ConnectionTraceLog.warn(TraceTag.MEDIA, "PTT AudioRecord read error=$read")
                        break
                    }
                }
            } finally {
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                runCatching { audioManager.mode = AudioManager.MODE_NORMAL }
                _status.value = _status.value.copy(
                    pttActive = false,
                    pttState = if (_status.value.pttError != null) PttPipelineState.ERROR else PttPipelineState.IDLE,
                    pttPacketRatePps = 0f
                )
                onStopped()
            }
        }
        return true
    }

    fun stopPtt() {
        pttJob?.cancel()
        pttJob = null
        runCatching { audioManager.mode = AudioManager.MODE_NORMAL }
        _status.value = _status.value.copy(
            pttActive = false,
            pttState = PttPipelineState.IDLE,
            pttPacketRatePps = 0f
        )
    }

    @UnstableApi
    fun getMuxerClassName(): String = Mp4Muxer::class.java.simpleName

    companion object {
        const val GOP_WINDOW_MS = 6500L
        const val MAX_GOP_FRAMES = 180
        const val PTT_SAMPLE_RATE_HZ = 8_000
        const val PTT_SAMPLES_PER_20MS = 160
    }
}
