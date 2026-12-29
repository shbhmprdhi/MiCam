package com.example.core.stream

import com.example.core.protocol.PureKotlinCodecs
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tanh

enum class AlarmPreset(val id: String, val label: String, val subtitle: String, val isPureSine: Boolean = false) {
    PURE_650HZ("pure_650hz", "650 Hz Test", "Pure 650 Hz warm steady sine", isPureSine = true),
    PURE_800HZ("pure_800hz", "800 Hz Test", "Pure 800 Hz steady sine", isPureSine = true),
    PURE_1000HZ("pure_1000hz", "1 kHz Test", "Pure 1,000 Hz steady sine", isPureSine = true),
    PURE_1250HZ("pure_1250hz", "1.25 kHz Test", "Pure 1,250 Hz crisp steady sine", isPureSine = true),
    PURE_1500HZ("pure_1500hz", "1.5 kHz Test", "Pure 1,500 Hz bright steady sine", isPureSine = true),
    PURE_2000HZ("pure_2000hz", "2 kHz Test", "Pure 2,000 Hz high steady sine", isPureSine = true),
    PURE_SWEEP("pure_sweep", "Pure Siren", "750 ↔ 1,450 Hz smooth pure sine", isPureSine = true),
    KLAXON_HILO("klaxon_hilo", "Piezo Hi-Lo", "960 ↔ 1,440 Hz 8-bit buzzer"),
    SECURITY_WAIL("security_wail", "Retro Siren", "880 ↔ 1,520 Hz stepped buzzer"),
    STROBE_ALERT("strobe_alert", "Piezo Beep", "1,280 Hz triple-beep buzzer"),
    CUSTOM("custom", "Custom Tone", "Loaded audio file")
}

/**
 * Pure Kotlin 8 kHz mono PCM -> ITU-T G.711 A-law synthesizers for:
 * - 7 clean pure-sine diagnostic/test tones modeled on `1 kHz Test` (zero harmonics, zero `tanh`,
 *   continuous phase, peak capped at 75% / -2.5 dBFS, 20 ms raised-cosine fade-in/out to 0).
 * - 3 crisp, speaker-safe 8-bit piezo buzzer presets tuned for the MJSXJ18CM small speaker.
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
            AlarmPreset.PURE_650HZ -> generatePureSinePcm(clampedSec, freqHz = 650.0)
            AlarmPreset.PURE_800HZ -> generatePureSinePcm(clampedSec, freqHz = 800.0)
            AlarmPreset.PURE_1000HZ -> generatePureSinePcm(clampedSec, freqHz = 1_000.0)
            AlarmPreset.PURE_1250HZ -> generatePureSinePcm(clampedSec, freqHz = 1_250.0)
            AlarmPreset.PURE_1500HZ -> generatePureSinePcm(clampedSec, freqHz = 1_500.0)
            AlarmPreset.PURE_2000HZ -> generatePureSinePcm(clampedSec, freqHz = 2_000.0)
            AlarmPreset.PURE_SWEEP -> generatePureSweepPcm(clampedSec)
            AlarmPreset.KLAXON_HILO -> generateKlaxonHiLoPcm(clampedSec)
            AlarmPreset.SECURITY_WAIL -> generateSecurityWailPcm(clampedSec)
            AlarmPreset.STROBE_ALERT -> generateStrobeAlertPcm(clampedSec)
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
     * Continuous pure-sine siren sweep (750 <-> 1,450 Hz, 1.0 s cycle, zero silent gaps,
     * zero harmonics, zero `tanh`) designed to sound as clean as `1 kHz Test` on small speakers.
     */
    fun generatePureSweepPcm(durationSec: Int): ShortArray {
        val totalSamples = durationSec.coerceIn(1, MAX_ALARM_SEC) * SAMPLE_RATE_HZ
        val fadeSamples = (FADE_MS * SAMPLE_RATE_HZ) / 1000
        val cycleSamples = SAMPLE_RATE_HZ // 1.0 s smooth up/down cycle
        val amp = (MAX_PCM_PEAK * 0.85).toInt()
        val pcm = ShortArray(totalSamples)
        var phase = 0.0
        for (i in 0 until totalSamples) {
            val cyclePos = (i % cycleSamples).toDouble() / cycleSamples.toDouble()
            // Smooth sinusoidal frequency modulation (750 Hz .. 1,450 Hz)
            val lfo = 0.5 * (1.0 - cos(TWO_PI * cyclePos))
            val freqHz = 750.0 + 700.0 * lfo
            val env = raisedCosineEnvelope(i, totalSamples, fadeSamples)
            pcm[i] = (sin(phase) * env * amp).toInt()
                .coerceIn(-MAX_PCM_PEAK, MAX_PCM_PEAK).toShort()
            phase += TWO_PI * freqHz / SAMPLE_RATE_HZ.toDouble()
            if (phase >= TWO_PI) phase -= TWO_PI
        }
        return pcm
    }

    /**
     * `Piezo Hi-Lo` (default 8-bit buzzer):
     * Crisp alternating 960 Hz <-> 1,440 Hz piezo tones every 260 ms using band-limited odd
     * harmonics (square-like 8-bit character without 8 kHz Nyquist aliasing or low-end mud).
     */
    private fun generateKlaxonHiLoPcm(durationSec: Int): ShortArray {
        val totalSamples = durationSec * SAMPLE_RATE_HZ
        val stepSamples = (260 * SAMPLE_RATE_HZ) / 1000 // 260 ms per tone
        val stepFadeSamples = (8 * SAMPLE_RATE_HZ) / 1000
        val fadeSamples = (FADE_MS * SAMPLE_RATE_HZ) / 1000
        val pcm = ShortArray(totalSamples)
        var phase = 0.0
        for (i in 0 until totalSamples) {
            val stepIdx = i / stepSamples
            val posInStep = i % stepSamples
            val freqHz = if (stepIdx % 2 == 0) 960.0 else 1_440.0
            val buzzer = piezoBuzzerSample(phase, freqHz)
            val stepEnv = raisedCosineEnvelope(posInStep, stepSamples, stepFadeSamples)
            val globalEnv = raisedCosineEnvelope(i, totalSamples, fadeSamples)
            pcm[i] = (buzzer * stepEnv * globalEnv * MAX_PCM_PEAK).toInt()
                .coerceIn(-MAX_PCM_PEAK, MAX_PCM_PEAK).toShort()
            phase += TWO_PI * freqHz / SAMPLE_RATE_HZ.toDouble()
            if (phase >= TWO_PI) phase -= TWO_PI
        }
        return pcm
    }

    /**
     * `Retro Siren` (8-bit stepped piezo siren):
     * Continuous-phase 8-step retro rise (880 -> 1,520 Hz over 800 ms) and crisp 4-step fall
     * (400 ms) with band-limited odd-harmonic buzzer timbre and zero DC offset.
     */
    private fun generateSecurityWailPcm(durationSec: Int): ShortArray {
        val totalSamples = durationSec * SAMPLE_RATE_HZ
        val riseSamples = (800 * SAMPLE_RATE_HZ) / 1000
        val fallSamples = (400 * SAMPLE_RATE_HZ) / 1000
        val cycleLen = riseSamples + fallSamples
        val fadeSamples = (FADE_MS * SAMPLE_RATE_HZ) / 1000
        val riseSteps = 8
        val fallSteps = 4
        val pcm = ShortArray(totalSamples)
        var phase = 0.0
        for (i in 0 until totalSamples) {
            val pos = i % cycleLen
            val freqHz = if (pos < riseSamples) {
                val step = (pos * riseSteps) / riseSamples
                880.0 + (640.0 * step.toDouble() / (riseSteps - 1).toDouble())
            } else {
                val fPos = pos - riseSamples
                val step = (fPos * fallSteps) / fallSamples
                1_520.0 - (640.0 * step.toDouble() / (fallSteps - 1).toDouble())
            }
            val buzzer = piezoBuzzerSample(phase, freqHz)
            val globalEnv = raisedCosineEnvelope(i, totalSamples, fadeSamples)
            pcm[i] = (buzzer * globalEnv * MAX_PCM_PEAK).toInt()
                .coerceIn(-MAX_PCM_PEAK, MAX_PCM_PEAK).toShort()
            phase += TWO_PI * freqHz / SAMPLE_RATE_HZ.toDouble()
            if (phase >= TWO_PI) phase -= TWO_PI
        }
        return pcm
    }

    /**
     * `Piezo Beep` (8-bit triple-beep alert):
     * Urgent 1,280 Hz piezo buzzer pattern (3 x 120 ms beeps, 40 ms silent gaps, 280 ms pause;
     * 720 ms cycle) with smooth 8 ms raised-cosine pulse edges and exact silence in gaps.
     */
    private fun generateStrobeAlertPcm(durationSec: Int): ShortArray {
        val totalSamples = durationSec * SAMPLE_RATE_HZ
        val onSamples = (120 * SAMPLE_RATE_HZ) / 1000
        val shortGap = (40 * SAMPLE_RATE_HZ) / 1000
        val longPause = (280 * SAMPLE_RATE_HZ) / 1000
        val pulsePeriod = onSamples + shortGap
        val cycleLen = 3 * onSamples + 2 * shortGap + longPause // 720 ms cycle
        val pulseFadeSamples = (8 * SAMPLE_RATE_HZ) / 1000
        val fadeSamples = (FADE_MS * SAMPLE_RATE_HZ) / 1000
        val pcm = ShortArray(totalSamples)
        var phase = 0.0
        val freqHz = 1_280.0
        val inc = TWO_PI * freqHz / SAMPLE_RATE_HZ.toDouble()
        for (i in 0 until totalSamples) {
            val pos = i % cycleLen
            val activeTripleSpan = 3 * onSamples + 2 * shortGap
            val inPulse = pos < activeTripleSpan && (pos % pulsePeriod) < onSamples
            if (!inPulse) {
                pcm[i] = 0
                phase = 0.0
                continue
            }
            val pulsePos = pos % pulsePeriod
            val buzzer = piezoBuzzerSample(phase, freqHz)
            val pulseEnv = raisedCosineEnvelope(pulsePos, onSamples, pulseFadeSamples)
            val globalEnv = raisedCosineEnvelope(i, totalSamples, fadeSamples)
            pcm[i] = (buzzer * pulseEnv * globalEnv * MAX_PCM_PEAK).toInt()
                .coerceIn(-MAX_PCM_PEAK, MAX_PCM_PEAK).toShort()
            phase += inc
            if (phase >= TWO_PI) phase -= TWO_PI
        }
        return pcm
    }

    /**
     * Band-limited odd-harmonic 8-bit piezo/buzzer waveform (zero DC offset, soft `tanh` knee,
     * upper harmonics rolled off well below the 4 kHz Nyquist limit to stay crisp at 8 kHz PCMA8).
     */
    private fun piezoBuzzerSample(phase: Double, freqHz: Double): Double {
        val h3 = 0.30 * nyquistTaper(3.0 * freqHz, fadeStart = 2_400.0, cutoff = 3_400.0)
        val h5 = 0.16 * nyquistTaper(5.0 * freqHz, fadeStart = 2_400.0, cutoff = 3_400.0)
        val raw = sin(phase) + h3 * sin(3.0 * phase) + h5 * sin(5.0 * phase)
        val norm = tanh(1.15)
        return tanh((raw / (1.0 + h3 + h5)) * 1.15) / norm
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

