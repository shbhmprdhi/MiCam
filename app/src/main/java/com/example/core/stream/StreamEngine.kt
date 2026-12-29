package com.example.core.stream

import android.graphics.Bitmap
import android.view.TextureView
import com.example.core.media.HevcDecoderLadder
import com.example.core.protocol.BurglarAlarmState
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.RealXiaomiProtocolEngine
import com.example.core.protocol.StreamQuality
import com.example.core.protocol.TransportMode
import kotlinx.coroutines.flow.StateFlow
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/**
 * Self-contained live stream facade (`core.stream`) coordinating local CS2+TCP/UDP,
 * MISS live video/audio/PTZ/PTT/Alarm, single-threaded HEVC MediaCodec actor, and
 * jitter-buffered live Opus AudioTrack. Exposes health/verification APIs for Labs.
 */
class StreamEngine(
    private val protocolEngine: RealXiaomiProtocolEngine
) {
    private val textureViewRefs = ConcurrentHashMap<String, WeakReference<TextureView>>()

    val cameraStates: StateFlow<List<CameraDeviceState>> = protocolEngine.cameraStates
    val alarmState: StateFlow<BurglarAlarmState> = protocolEngine.alarmState

    fun registerTextureView(cameraId: String, textureView: TextureView?) {
        val ladder = runCatching { protocolEngine.getDecoderLadder(cameraId) }.getOrNull()
        if (textureView == null) {
            textureViewRefs.remove(cameraId)
            ladder?.greenFrameSampler = null
        } else {
            textureViewRefs[cameraId] = WeakReference(textureView)
            ladder?.greenFrameSampler = {
                checkGreenFrame(cameraId)?.let { it.greenDominantRatio * 100f }
            }
        }
    }

    fun forceCodecRecreate(cameraId: String) {
        protocolEngine.getDecoderLadder(cameraId).forceRecreate()
    }

    fun getDecoderState(cameraId: String) =
        protocolEngine.getDecoderLadder(cameraId).state.value

    fun runGreenFramePct(cameraId: String): Float? =
        checkGreenFrame(cameraId)?.let { it.greenDominantRatio * 100f }

    fun getDecoderLadder(cameraId: String): HevcDecoderLadder =
        protocolEngine.getDecoderLadder(cameraId)

    fun setAppResumed(resumed: Boolean) = protocolEngine.setAppResumed(resumed)

    suspend fun startFeeds() = protocolEngine.start()

    suspend fun stopFeedsForNonFeedScreen(screenName: String) =
        protocolEngine.stopFeedsForNonFeedScreen(screenName)

    suspend fun switchQuality(cameraId: String, quality: StreamQuality) =
        protocolEngine.requestStreamQuality(cameraId, quality, warmHandoff = false)

    suspend fun setMuted(cameraId: String, muted: Boolean) =
        protocolEngine.setCameraMuted(cameraId, muted)

    suspend fun toggleTransport(cameraId: String, mode: TransportMode) =
        protocolEngine.toggleTransportMode(cameraId, mode)

    suspend fun sendPtz(cameraId: String, panDelta: Int, tiltDelta: Int) =
        protocolEngine.sendPtzCommand(cameraId, panDelta, tiltDelta)

    fun triggerBurglarAlarm(
        cameraId: String,
        durationSec: Int,
        preset: AlarmPreset = AlarmPreset.KLAXON_HILO,
        customPcmaBytes: ByteArray? = null,
        customLabel: String? = null
    ): Boolean =
        protocolEngine.triggerBurglarAlarm(cameraId, durationSec, preset, customPcmaBytes, customLabel)

    fun stopBurglarAlarm(cameraId: String? = null) =
        protocolEngine.stopBurglarAlarm(cameraId)

    /**
     * Labs API: samples a 64x36 bitmap from the live TextureView to detect solid green-frame corruption.
     */
    fun checkGreenFrame(cameraId: String): GreenFrameResult? {
        val tv = textureViewRefs[cameraId]?.get() ?: return null
        if (!tv.isAvailable) return null
        val bmp: Bitmap = runCatching {
            tv.getBitmap(GreenFrameDetector.SAMPLE_WIDTH, GreenFrameDetector.SAMPLE_HEIGHT)
        }.getOrNull() ?: return null
        return try {
            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            GreenFrameDetector.analyze(pixels, w, h)
        } finally {
            bmp.recycle()
        }
    }

    /**
     * Labs API: reports cumulative AudioTrack underruns for a camera's live Opus player.
     */
    fun getAudioUnderrunCount(cameraId: String): Int =
        protocolEngine.getAudioUnderrunCount(cameraId)

    /**
     * Labs API: transmits a 1-second 440 Hz PCMA8 test tone (50 pkt/s) over MISS 0x106->0x107->0x108.
     */
    suspend fun run440HzToneTest(cameraId: String): Result<String> =
        protocolEngine.playTestTone440Hz(cameraId)

    /**
     * Labs API: read-only allowlisted query for `MISS 0x10B` (`CMD_AUDIO_FORMAT_REQ`).
     */
    suspend fun queryAudioFormat(cameraId: String): Result<String> =
        protocolEngine.queryAudioFormat(cameraId)

    /**
     * Pure-Android frame snapshot helper for callers (e.g., phone-only Surveillance engine).
     * Returns an unmarked ARGB_8888 bitmap from the live TextureView without adding any native deps.
     */
    fun captureFrameBitmap(cameraId: String, maxWidth: Int = 640, maxHeight: Int = 360): Bitmap? {
        val tv = textureViewRefs[cameraId]?.get() ?: return null
        if (!tv.isAvailable) return null
        return runCatching { tv.getBitmap(maxWidth, maxHeight) }.getOrNull()
    }

    fun hasActiveTextureView(cameraId: String): Boolean {
        val tv = textureViewRefs[cameraId]?.get() ?: return false
        return tv.isAvailable
    }

    fun resolveCameraIdByDid(didOrId: String): String? {
        val cams = cameraStates.value
        return cams.firstOrNull { it.did == didOrId || it.id == didOrId }?.id
    }

    fun pauseVideoForCamera(cameraId: String) {
        protocolEngine.getDecoderLadder(cameraId).detachSurface()
    }
}
