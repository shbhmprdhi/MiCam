package com.example.core.stream

import com.example.core.protocol.PureKotlinCodecs
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tanh

enum class AlarmPreset(val id: String, val label: String, val subtitle: String) {
    KLAXON_HILO("klaxon_hilo", "Klaxon Hi-Lo", "680 ↔ 1,020 Hz horn"),
    SECURITY_WAIL("security_wail", "Security Wail", "650 ↔ 1,350 Hz siren"),
    STROBE_ALERT("strobe_alert", "Strobe Alert", "900 + 1,180 Hz double-pulse"),
    PURE_1000HZ("pure_1000hz", "1 kHz Test", "Pure 1,000 Hz steady sine"),
    CUSTOM("custom", "Custom Tone", "Loaded audio file")
}

/**
 * Pure Kotlin 8 kHz mono PCM -> ITU-T G.711 A-law synthesizers for:
 * - 3 authoritative, speaker-safe Burglar Alarm horn/siren presets (soft-clipped 2nd/3rd harmonics,
 *   NO harsh square waves, peak strictly capped at 75% / -2.5 dBFS, 20 ms smooth fade-in/out).
 * - Custom tone PCMA8 frame slicing / looping + local phone preview decoding.
 * - Labs 440 Hz PTT audio verification tone (`160 B @ 20 ms`, 50 pkt/s).
 */
object AlarmAndToneSynthesizer {
    const val SAMPLE_RATE_HZ = 8_000
    const val FRAME_SAMPLES = 160 // 20 ms @ 8 kHz
    const val FRAME_DURATION_MS = 20L
    const val MIN_ALARM_SEC = 3
    const val MAX_ALARM_SEC = 10
    const val ALARM_COOLDOWN_MS = 2_000L
    const val ALAW_SILENCE_BYTE: Byte = 0xD5.toByte()
    private const val TWO_PI = 2.0 * PI

    // Peak strictly capped at 75% (-2.5 dBFS) to protect small camera speaker coils
    const val MAX_AMPLITUDE_RATIO = 0.75
    const val MAX_PCM_PEAK = (32767.0 * MAX_AMPLITUDE_RATIO).toInt() // 24575
    const val FADE_MS = 20

    /**
     * Generates silent ITU-T G.711 A-law (`0xD5`) 160-byte frames for pre-buffering the camera FIFO.
     */
    fun buildSilenceFrames(count: Int): List<ByteArray> =
        if (count <= 0) emptyList() else List(count) { ByteArray(FRAME_SAMPLES) { ALAW_SILENCE_BYTE } }

    /**
     * Generates a clean 440 Hz PCMA8 test tone packaged into 160-byte frames (20 ms each).
     */
    fun generate440HzToneFrames(durationMs: Int = 1_000): List<ByteArray> {
        val totalSamples = ((durationMs.coerceAtLeast(20) * SAMPLE_RATE_HZ) / 1000)
            .let { if (it % FRAME_SAMPLES == 0) it else ((it / FRAME_SAMPLES) + 1) * FRAME_SAMPLES }
        val fadeSamples = (FADE_MS * SAMPLE_RATE_HZ) / 1000
        val pcm = ShortArray(totalSamples)
        var phase = 0.0
        val phaseInc = 2.0 * PI * 440.0 / SAMPLE_RATE_HZ.toDouble()
        for (i in 0 until totalSamples) {
            val env = envelope(i, totalSamples, fadeSamples)
            val sample = sin(phase) * env * 0.55 * 32767.0
            pcm[i] = sample.toInt().coerceIn(-MAX_PCM_PEAK, MAX_PCM_PEAK).toShort()
            phase += phaseInc
            if (phase >= TWO_PI) phase -= TWO_PI
        }
        return chunkPcmToAlawFrames(pcm)
    }

    fun generateSecuritySirenPcm(
        durationSec: Int,
        preset: AlarmPreset = AlarmPreset.KLAXON_HILO
    ): ShortArray {
        val clampedSec = durationSec.coerceIn(1, MAX_ALARM_SEC)
        return when (preset) {
            AlarmPreset.KLAXON_HILO -> generateKlaxonHiLoPcm(clampedSec)
            AlarmPreset.SECURITY_WAIL -> generateSecurityWailPcm(clampedSec)
            AlarmPreset.STROBE_ALERT -> generateStrobeAlertPcm(clampedSec)
            AlarmPreset.PURE_1000HZ -> generatePureSinePcm(clampedSec, freqHz = 1_000.0)
            AlarmPreset.CUSTOM -> generateKlaxonHiLoPcm(clampedSec)
        }
    }

    /**
     * Pure steady sine wave diagnostic tone (zero harmonics, zero sweep, zero clipping)
     * for isolating synthesis vs. transport/FIFO jitter on the physical camera speaker.
     */
    fun generatePureSinePcm(durationSec: Int, freqHz: Double = 1_000.0): ShortArray {
        val totalSamples = durationSec.coerceIn(1, MAX_ALARM_SEC) * SAMPLE_RATE_HZ
        val fadeSamples = (FADE_MS * SAMPLE_RATE_HZ) / 1000
        val amp = (MAX_PCM_PEAK * 0.85).toInt()
        val pcm = ShortArray(totalSamples)
        var phase = 0.0
        val phaseInc = TWO_PI * freqHz / SAMPLE_RATE_HZ.toDouble()
        for (i in 0 until totalSamples) {
            val env = raisedCosineEnvelope(i, totalSamples, fadeSamples)
            pcm[i] = (sin(phase) * env * amp).toInt()
                .coerceIn(-MAX_PCM_PEAK, MAX_PCM_PEAK).toShort()
            phase += phaseInc
            if (phase >= TWO_PI) phase -= TWO_PI
        }
        return pcm
    }

    /**
     * `Klaxon Hi-Lo` (default authoritative burglar horn):
     * Rhythmic 680 Hz <-> 1,020 Hz alternation every 400 ms with gentle 2nd/3rd harmonic warmth
     * soft-clipped via `tanh`, 20 ms fade-in/out.
     */
    private fun generateKlaxonHiLoPcm(durationSec: Int): ShortArray {
        val totalSamples = durationSec * SAMPLE_RATE_HZ
        val stepSamples = (400 * SAMPLE_RATE_HZ) / 1000 // 400 ms per tone
        val fadeSamples = (FADE_MS * SAMPLE_RATE_HZ) / 1000
        val norm = tanh(1.1)
        val pcm = ShortArray(totalSamples)
        var phase = 0.0
        for (i in 0 until totalSamples) {
            val stepIdx = i / stepSamples
            val posInStep = i % stepSamples
            val freqHz = if (stepIdx % 2 == 0) 680.0 else 1_020.0
            // Gentle band-limited 2nd + 3rd harmonic warmth (tapered well below 4 kHz Nyquist)
            val h2 = 0.24 * nyquistTaper(2.0 * freqHz)
            val h3 = 0.10 * nyquistTaper(3.0 * freqHz)
            val raw = sin(phase) + h2 * sin(2.0 * phase) + h3 * sin(3.0 * phase)
            val maxSum = 1.0 + h2 + h3
            val soft = tanh((raw / maxSum) * 1.1) / norm
            val stepEnv = raisedCosineEnvelope(posInStep, stepSamples, (8 * SAMPLE_RATE_HZ) / 1000)
            val globalEnv = raisedCosineEnvelope(i, totalSamples, fadeSamples)
            pcm[i] = (soft * stepEnv * globalEnv * MAX_PCM_PEAK).toInt()
                .coerceIn(-MAX_PCM_PEAK, MAX_PCM_PEAK).toShort()
            phase += TWO_PI * freqHz / SAMPLE_RATE_HZ.toDouble()
            if (phase >= TWO_PI) phase -= TWO_PI
        }
        return pcm
    }

    /**
     * `Security Wail`:
     * Continuous slow sweeping 650 Hz <-> 1,350 Hz siren (1.2 s rise, 0.6 s fall, zero chirpy gaps).
     * Harmonics taper smoothly below the 4 kHz Nyquist limit to prevent metallic aliasing warble.
     */
    private fun generateSecurityWailPcm(durationSec: Int): ShortArray {
        val totalSamples = durationSec * SAMPLE_RATE_HZ
        val riseSamples = (1_200 * SAMPLE_RATE_HZ) / 1000
        val fallSamples = (600 * SAMPLE_RATE_HZ) / 1000
        val cycleLen = riseSamples + fallSamples
        val fadeSamples = (FADE_MS * SAMPLE_RATE_HZ) / 1000
        val pcm = ShortArray(totalSamples)
        var phase = 0.0
        for (i in 0 until totalSamples) {
            val pos = i % cycleLen
            val normSweep = if (pos < riseSamples) {
                pos.toDouble() / riseSamples.toDouble()
            } else {
                1.0 - ((pos - riseSamples).toDouble() / fallSamples.toDouble())
            }
            val freqHz = 650.0 + (1_350.0 - 650.0) * normSweep
            val h2 = 0.16 * nyquistTaper(2.0 * freqHz, fadeStart = 1_900.0, cutoff = 2_600.0)
            val h3 = 0.06 * nyquistTaper(3.0 * freqHz, fadeStart = 1_900.0, cutoff = 2_600.0)
            val raw = sin(phase) + h2 * sin(2.0 * phase) + h3 * sin(3.0 * phase)
            val normalized = raw / (1.0 + h2 + h3)
            val globalEnv = raisedCosineEnvelope(i, totalSamples, fadeSamples)
            pcm[i] = (normalized * globalEnv * MAX_PCM_PEAK).toInt()
                .coerceIn(-MAX_PCM_PEAK, MAX_PCM_PEAK).toShort()
            phase += TWO_PI * freqHz / SAMPLE_RATE_HZ.toDouble()
            if (phase >= TWO_PI) phase -= TWO_PI
        }
        return pcm
    }

    /**
     * `Strobe Alert`:
     * Urgent double-pulse 900 Hz + 1,180 Hz chord (250 ms on, 80 ms gap, 250 ms on, 220 ms pause).
     */
    private fun generateStrobeAlertPcm(durationSec: Int): ShortArray {
        val totalSamples = durationSec * SAMPLE_RATE_HZ
        val onSamples = (250 * SAMPLE_RATE_HZ) / 1000
        val shortGap = (80 * SAMPLE_RATE_HZ) / 1000
        val longPause = (220 * SAMPLE_RATE_HZ) / 1000
        val cycleLen = onSamples + shortGap + onSamples + longPause // 800 ms cycle
        val fadeSamples = (FADE_MS * SAMPLE_RATE_HZ) / 1000
        val norm = tanh(1.1)
        val pcm = ShortArray(totalSamples)
        var p1 = 0.0
        var p2 = 0.0
        val inc1 = TWO_PI * 900.0 / SAMPLE_RATE_HZ.toDouble()
        val inc2 = TWO_PI * 1_180.0 / SAMPLE_RATE_HZ.toDouble()
        val h2Weight = 0.12 * nyquistTaper(2.0 * 900.0)
        for (i in 0 until totalSamples) {
            val pos = i % cycleLen
            val pulsePos = when {
                pos < onSamples -> pos
                pos in (onSamples + shortGap) until (onSamples + shortGap + onSamples) ->
                    pos - (onSamples + shortGap)
                else -> -1
            }
            if (pulsePos < 0) {
                pcm[i] = 0
                continue
            }
            val chord = (0.55 * sin(p1) + 0.45 * sin(p2) + h2Weight * sin(2.0 * p1)) / (1.0 + h2Weight)
            val soft = tanh(chord * 1.1) / norm
            val pulseEnv = raisedCosineEnvelope(pulsePos, onSamples, (10 * SAMPLE_RATE_HZ) / 1000)
            val globalEnv = raisedCosineEnvelope(i, totalSamples, fadeSamples)
            pcm[i] = (soft * pulseEnv * globalEnv * MAX_PCM_PEAK).toInt()
                .coerceIn(-MAX_PCM_PEAK, MAX_PCM_PEAK).toShort()
            p1 += inc1
            if (p1 >= TWO_PI) p1 -= TWO_PI
            p2 += inc2
            if (p2 >= TWO_PI) p2 -= TWO_PI
        }
        return pcm
    }

    /**
     * Smooth raised-cosine roll-off keeping harmonics safely below the 4 kHz Nyquist limit.
     */
    private fun nyquistTaper(
        harmonicHz: Double,
        fadeStart: Double = 2_400.0,
        cutoff: Double = 3_400.0
    ): Double = when {
        harmonicHz <= fadeStart -> 1.0
        harmonicHz >= cutoff -> 0.0
        else -> {
            val t = (harmonicHz - fadeStart) / (cutoff - fadeStart)
            0.5 * (1.0 + cos(PI * t))
        }
    }

    fun generateSecuritySirenFrames(
        durationSec: Int,
        preset: AlarmPreset = AlarmPreset.KLAXON_HILO
    ): List<ByteArray> = chunkPcmToAlawFrames(generateSecuritySirenPcm(durationSec, preset))

    /**
     * Slices/loops cached `PCMA8` bytes (`custom_alarm.pcma`) cleanly to exact `durationSec * 50` 160-byte frames.
     */
    fun sliceOrLoopPcmaFrames(pcmaBytes: ByteArray, durationSec: Int): List<ByteArray> {
        val targetFrames = durationSec.coerceIn(1, MAX_ALARM_SEC) * 50
        if (pcmaBytes.size < FRAME_SAMPLES) return generateSecuritySirenFrames(durationSec, AlarmPreset.KLAXON_HILO)
        val out = ArrayList<ByteArray>(targetFrames)
        var offset = 0
        for (i in 0 until targetFrames) {
            val frame = ByteArray(FRAME_SAMPLES)
            for (j in 0 until FRAME_SAMPLES) {
                frame[j] = pcmaBytes[(offset + j) % pcmaBytes.size]
            }
            offset = (offset + FRAME_SAMPLES) % pcmaBytes.size
            out.add(frame)
        }
        return out
    }

    /**
     * Normalises & hard-limits raw 8 kHz mono PCM16 to 75% (-2.5 dBFS) and applies 20 ms fade-in/out.
     */
    fun normalizeAndLimitPcm16(input: ShortArray): ShortArray {
        if (input.isEmpty()) return input
        var maxAbs = 0
        for (s in input) {
            val a = kotlin.math.abs(s.toInt())
            if (a > maxAbs) maxAbs = a
        }
        val gain = if (maxAbs > 0) (MAX_PCM_PEAK.toDouble() / maxAbs.toDouble()).coerceAtMost(4.0) else 1.0
        val fadeSamples = (FADE_MS * SAMPLE_RATE_HZ) / 1000
        val out = ShortArray(input.size)
        for (i in input.indices) {
            val env = envelope(i, input.size, fadeSamples)
            val scaled = input[i].toDouble() * gain * env
            out[i] = scaled.toInt().coerceIn(-MAX_PCM_PEAK, MAX_PCM_PEAK).toShort()
        }
        return out
    }

    fun decodePcmaToPcm16(pcma: ByteArray): ShortArray {
        val out = ShortArray(pcma.size)
        for (i in pcma.indices) {
            out[i] = decodeAlawSample(pcma[i])
        }
        return out
    }

    private fun decodeAlawSample(alaw: Byte): Short {
        var a = (alaw.toInt() and 0xFF) xor 0x55
        var t = (a and 0x0F) shl 4
        val seg = (a and 0x70) shr 4
        when (seg) {
            0 -> t += 8
            1 -> t += 0x108
            else -> {
                t += 0x108
                t = t shl (seg - 1)
            }
        }
        return if ((a and 0x80) != 0) t.toShort() else (-t).toShort()
    }

    private fun envelope(index: Int, total: Int, fadeSamples: Int): Double =
        raisedCosineEnvelope(index, total, fadeSamples)

    private fun raisedCosineEnvelope(index: Int, total: Int, fadeSamples: Int): Double {
        if (fadeSamples <= 0 || total <= 0) return 1.0
        val fadeIn = (index.toDouble() / fadeSamples.toDouble()).coerceIn(0.0, 1.0)
        val fadeOut = ((total - 1 - index).toDouble() / fadeSamples.toDouble()).coerceIn(0.0, 1.0)
        val linear = minOf(fadeIn, fadeOut)
        return 0.5 * (1.0 - cos(PI * linear))
    }

    fun chunkPcmToAlawFrames(pcm: ShortArray): List<ByteArray> {
        val frames = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < pcm.size) {
            val end = minOf(offset + FRAME_SAMPLES, pcm.size)
            val chunk = ShortArray(FRAME_SAMPLES)
            System.arraycopy(pcm, offset, chunk, 0, end - offset)
            frames.add(PureKotlinCodecs.encodePcm16ToAlaw(chunk))
            offset += FRAME_SAMPLES
        }
        return frames
    }
}

data class GreenFrameResult(
    val isSolidGreen: Boolean,
    val greenDominantRatio: Float,
    val avgRed: Float,
    val avgGreen: Float,
    val avgBlue: Float,
    val sampleCount: Int
)

/**
 * Samples decoded ARGB frames (32x18) to detect solid green-frame YUV (0,0,0) reference corruption.
 */
object GreenFrameDetector {
    const val SAMPLE_WIDTH = 32
    const val SAMPLE_HEIGHT = 18
    private const val GREEN_CHANNEL_DELTA = 35
    private const val MAX_RB_VALUE = 45
    private const val GREEN_RATIO_THRESHOLD = 0.65f

    fun analyze(argbPixels: IntArray, width: Int, height: Int): GreenFrameResult {
        if (argbPixels.isEmpty() || width <= 0 || height <= 0) {
            return GreenFrameResult(false, 0f, 0f, 0f, 0f, 0)
        }
        var greenHits = 0
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        val n = argbPixels.size
        for (px in argbPixels) {
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            sumR += r
            sumG += g
            sumB += b
            if (g > r + GREEN_CHANNEL_DELTA && g > b + GREEN_CHANNEL_DELTA && r < MAX_RB_VALUE && b < MAX_RB_VALUE) {
                greenHits++
            }
        }
        val ratio = greenHits.toFloat() / n.toFloat()
        return GreenFrameResult(
            isSolidGreen = ratio >= GREEN_RATIO_THRESHOLD,
            greenDominantRatio = ratio,
            avgRed = sumR.toFloat() / n.toFloat(),
            avgGreen = sumG.toFloat() / n.toFloat(),
            avgBlue = sumB.toFloat() / n.toFloat(),
            sampleCount = n
        )
    }
}

