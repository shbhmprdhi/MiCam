package com.example.core.stream

import com.example.core.protocol.MissCommands
import com.example.core.protocol.MissWireCodec
import com.example.core.protocol.formatTitleCaseCameraName
import com.example.feature.timeline.TimelineFormatters
import com.example.feature.timeline.TimelineSourceTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class StreamEngineAndAlarmTest {

    @Test
    fun tone440Hz_produces160ByteNonSilentFrames() {
        val frames = AlarmAndToneSynthesizer.generate440HzToneFrames(durationMs = 1_000)
        assertEquals(50, frames.size)
        assertTrue(frames.all { it.size == AlarmAndToneSynthesizer.FRAME_SAMPLES })
        // Silence encodes to 0xD5 in G.711 A-law; a 440 Hz tone must contain active non-silence bytes
        val activeBytes = frames.sumOf { frame -> frame.count { (it.toInt() and 0xFF) != 0xD5 } }
        assertTrue("Expected active 440 Hz audio samples", activeBytes > frames.size * 100)
    }

    @Test
    fun securitySirenPresets_capAmplitudeAt75Percent_andFadeCleanly() {
        val builtInPresets = listOf(
            AlarmPreset.KLAXON_HILO,
            AlarmPreset.SECURITY_WAIL,
            AlarmPreset.STROBE_ALERT
        )
        for (preset in builtInPresets) {
            val pcm = AlarmAndToneSynthesizer.generateSecuritySirenPcm(durationSec = 3, preset = preset)
            assertEquals(3 * AlarmAndToneSynthesizer.SAMPLE_RATE_HZ, pcm.size)
            val maxAbs = pcm.maxOf { abs(it.toInt()) }
            assertTrue(
                "${preset.id} peak $maxAbs exceeded 75% limit ${AlarmAndToneSynthesizer.MAX_PCM_PEAK}",
                maxAbs <= AlarmAndToneSynthesizer.MAX_PCM_PEAK
            )
            assertTrue("${preset.id} should be clearly audible (peak=$maxAbs)", maxAbs > 10_000)
            assertEquals("${preset.id} must fade in from 0", 0, pcm.first().toInt())
            assertEquals("${preset.id} must fade out to 0", 0, pcm.last().toInt())
        }

        // Piezo Beep (Strobe Alert) triple-beep must contain explicit silent gaps between beeps and in pause
        val strobePcm = AlarmAndToneSynthesizer.generateSecuritySirenPcm(durationSec = 3, preset = AlarmPreset.STROBE_ALERT)
        val interBeepGapSample = (140 * AlarmAndToneSynthesizer.SAMPLE_RATE_HZ) / 1000
        val cyclePauseSample = (580 * AlarmAndToneSynthesizer.SAMPLE_RATE_HZ) / 1000
        assertEquals("Piezo Beep inter-beep gap should be silent", 0, strobePcm[interBeepGapSample].toInt())
        assertEquals("Piezo Beep cycle pause should be silent", 0, strobePcm[cyclePauseSample].toInt())
    }

    @Test
    fun sliceOrLoopPcmaFrames_andNormalizeAndLimitPcm16_enforceSafetyBounds() {
        // 1 second of custom PCMA8 tone looped cleanly to 5 seconds = 250 x 160B frames
        val oneSecPcma = AlarmAndToneSynthesizer.generateSecuritySirenFrames(1, AlarmPreset.KLAXON_HILO)
            .flatMap { it.toList() }.toByteArray()
        val looped = AlarmAndToneSynthesizer.sliceOrLoopPcmaFrames(oneSecPcma, durationSec = 5)
        assertEquals(250, looped.size)
        assertTrue(looped.all { it.size == AlarmAndToneSynthesizer.FRAME_SAMPLES })

        // Loud full-scale input must be hard-limited to <= 75% (-2.5 dBFS) with fade edges
        val loud = ShortArray(8_000) { if (it % 2 == 0) Short.MAX_VALUE else Short.MIN_VALUE }
        val limited = AlarmAndToneSynthesizer.normalizeAndLimitPcm16(loud)
        val maxAbs = limited.maxOf { abs(it.toInt()) }
        assertTrue("Limited peak $maxAbs exceeded ${AlarmAndToneSynthesizer.MAX_PCM_PEAK}", maxAbs <= AlarmAndToneSynthesizer.MAX_PCM_PEAK)
        assertEquals(0, limited.first().toInt())
        assertEquals(0, limited.last().toInt())
    }

    @Test
    fun securitySiren_clampsDurationToMax10Seconds() {
        val pcm = AlarmAndToneSynthesizer.generateSecuritySirenPcm(durationSec = 99)
        assertEquals(AlarmAndToneSynthesizer.MAX_ALARM_SEC * AlarmAndToneSynthesizer.SAMPLE_RATE_HZ, pcm.size)
    }

    @Test
    fun greenFrameDetector_flagsSolidGreen_andPassesNormalImage() {
        val solidGreen = IntArray(64 * 36) { 0xFF00C800.toInt() }
        val greenResult = GreenFrameDetector.analyze(solidGreen, 64, 36)
        assertTrue(greenResult.isSolidGreen)
        assertTrue(greenResult.greenDominantRatio > 0.99f)

        val neutralGray = IntArray(64 * 36) { 0xFF707070.toInt() }
        val grayResult = GreenFrameDetector.analyze(neutralGray, 64, 36)
        assertFalse(grayResult.isSolidGreen)
        assertEquals(0f, grayResult.greenDominantRatio, 0.001f)
    }

    @Test
    fun buildAudioTxHeader_writesMonotonicTimestampsAndSeq() {
        val ts = 12345L
        val seq = 42
        val header = MissWireCodec.buildAudioTxHeader(
            sealedPayloadLen = 188,
            codec = MissCommands.CODEC_ALAW_8K,
            timestampMs = ts,
            seq = seq
        )
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(188, bb.getInt(0))
        assertEquals(MissCommands.CODEC_ALAW_8K, bb.getInt(4))
        assertEquals(ts.toInt(), bb.getInt(8))
        assertEquals(seq, bb.getInt(12))
        assertEquals(ts, bb.getLong(16))
    }

    @Test
    fun audioFramePacer_steadyCadence_reportsZeroLateFramesAndNoClamps() {
        val intervalNs = 20_000_000L
        var clockNs = 1_000_000_000L
        val sendTimes = mutableListOf<Long>()
        val stats = AudioFramePacer.runPacedFramesBlocking(
            totalFrames = 50,
            intervalNs = intervalNs,
            nanoTime = { clockNs },
            parkNanos = { sleepNs -> clockNs += sleepNs },
            sendFrame = {
                sendTimes.add(clockNs)
                clockNs += 1_000_000L // 1 ms encode/write overhead
                null
            }
        )
        assertNull(stats.error)
        assertEquals(50, stats.sentPkts)
        assertEquals(50, stats.totalPkts)
        assertEquals(0, stats.lateFrames)
        assertEquals(0, stats.clampedStalls)
        assertEquals(20.0, stats.avgGapMs, 0.01)
        assertEquals(20.0, stats.maxGapMs, 0.01)
        assertEquals(50, sendTimes.size)
        for (i in 1 until sendTimes.size) {
            assertEquals(intervalNs, sendTimes[i] - sendTimes[i - 1])
        }
    }

    @Test
    fun audioFramePacer_clampsDeadlineAfterStall_preventingBurstFlood() {
        val intervalNs = 20_000_000L
        var clockNs = 0L
        val sendTimes = mutableListOf<Long>()
        val stats = AudioFramePacer.runPacedFramesBlocking(
            totalFrames = 8,
            intervalNs = intervalNs,
            nanoTime = { clockNs },
            parkNanos = { sleepNs -> clockNs += sleepNs },
            sendFrame = { idx ->
                sendTimes.add(clockNs)
                // Simulate a 100 ms stall while transmitting frame #2
                clockNs += if (idx == 2) 100_000_000L else 500_000L
                null
            }
        )
        assertNull(stats.error)
        assertEquals(8, stats.sentPkts)
        assertEquals(1, stats.clampedStalls)
        assertEquals(1, stats.lateFrames)
        assertTrue("maxGapMs should reflect the 100 ms stall", stats.maxGapMs >= 99.0)
        // Crucially, every consecutive pair after the stall must stay >= 20 ms apart (zero burst flood)
        for (i in 1 until sendTimes.size) {
            val gap = sendTimes[i] - sendTimes[i - 1]
            assertTrue("Frame $i burst too close to previous frame: ${gap / 1_000_000.0} ms", gap >= intervalNs)
        }
    }

    @Test
    fun audioFramePacer_stopsPromptlyWhenCancelled() {
        val cancelled = AtomicBoolean(false)
        var clockNs = 0L
        val stats = AudioFramePacer.runPacedFramesBlocking(
            totalFrames = 50,
            cancelled = cancelled,
            nanoTime = { clockNs },
            parkNanos = { sleepNs -> clockNs += sleepNs },
            sendFrame = { idx ->
                if (idx == 4) cancelled.set(true)
                null
            }
        )
        assertEquals("cancelled", stats.error)
        assertEquals(5, stats.sentPkts)
    }

    @Test
    fun computeNextDeadlineNs_allowsSingleBriefCatchup_clampsBeyondOneInterval() {
        val intervalNs = 20_000_000L
        // 5 ms past ideal next (25 ms vs 20 ms): allowed single catch-up (not clamped)
        val slightLate = AudioFramePacer.computeNextDeadlineNs(prevDeadlineNs = 0L, nowNs = 25_000_000L, intervalNs = intervalNs)
        assertFalse(slightLate.clamped)
        assertEquals(20_000_000L, slightLate.nextDeadlineNs)

        // 30 ms past ideal next (50 ms vs 20 ms): clamped forward to now + 20 ms = 70 ms
        val stall = AudioFramePacer.computeNextDeadlineNs(prevDeadlineNs = 0L, nowNs = 50_000_000L, intervalNs = intervalNs)
        assertTrue(stall.clamped)
        assertEquals(70_000_000L, stall.nextDeadlineNs)
    }

    @Test
    fun timelineFormatters_removesTelegramTab_andFlagsFutureDates() {
        val tabs = TimelineSourceTab.entries.map { it.name }
        assertEquals(listOf("LOCAL", "MICRO_SD"), tabs)
        assertFalse(tabs.contains("TELEGRAM_ARCHIVE"))

        val today = "2026-05-10"
        assertFalse(TimelineFormatters.isFutureDateKey("2026-05-09", today))
        assertFalse(TimelineFormatters.isFutureDateKey("2026-05-10", today))
        assertTrue(TimelineFormatters.isFutureDateKey("2026-05-11", today))

        val week = TimelineFormatters.buildWeekStrip(today, emptySet(), emptySet(), todayKey = today)
        assertEquals(7, week.size)
        assertTrue(week.last().isFuture)
        assertFalse(week.first().isFuture)
    }

    @Test
    fun formatTitleCaseCameraName_splitsCamelCaseCleanly() {
        assertEquals("Ground Floor", formatTitleCaseCameraName("GroundFloor"))
        assertEquals("Main Floor", formatTitleCaseCameraName("MainFloor"))
        assertEquals("Ground Floor", formatTitleCaseCameraName("ground_floor"))
    }

    @Test
    fun alarmCooldown_isTwoSeconds_andSilencePreBufferUsesAlaw0xD5() {
        assertEquals(2_000L, AlarmAndToneSynthesizer.ALARM_COOLDOWN_MS)
        val preBuf = AlarmAndToneSynthesizer.buildSilenceFrames(4)
        assertEquals(4, preBuf.size)
        assertTrue(preBuf.all { f -> f.size == 160 && f.all { it == AlarmAndToneSynthesizer.ALAW_SILENCE_BYTE } })
    }

    @Test
    fun pure1000HzDiagnosticTone_hasExpectedZeroCrossingsAndNoClicks() {
        val pcm = AlarmAndToneSynthesizer.generateSecuritySirenPcm(durationSec = 3, preset = AlarmPreset.PURE_1000HZ)
        assertEquals(3 * AlarmAndToneSynthesizer.SAMPLE_RATE_HZ, pcm.size)
        assertEquals(0, pcm.first().toInt())
        assertEquals(0, pcm.last().toInt())
        val maxAbs = pcm.maxOf { abs(it.toInt()) }
        assertTrue("1 kHz tone peak $maxAbs out of expected range", maxAbs in 15_000..AlarmAndToneSynthesizer.MAX_PCM_PEAK)
        // Measure zero crossings in the steady middle 1 second (1000 Hz -> ~2000 crossings/sec)
        var crossings = 0
        val start = 8_000
        val end = 16_000
        for (i in start + 1 until end) {
            if ((pcm[i - 1] < 0 && pcm[i] >= 0) || (pcm[i - 1] >= 0 && pcm[i] < 0)) {
                crossings++
            }
        }
        assertTrue("Expected ~2000 zero crossings/s for 1 kHz sine, got $crossings", crossings in 1_980..2_020)
    }

    @Test
    fun allPureSineTestTones_areCleanContinuousZeroDcAndCapped() {
        val expectedHz = mapOf(
            AlarmPreset.PURE_650HZ to 650,
            AlarmPreset.PURE_800HZ to 800,
            AlarmPreset.PURE_1000HZ to 1_000,
            AlarmPreset.PURE_1250HZ to 1_250,
            AlarmPreset.PURE_1500HZ to 1_500,
            AlarmPreset.PURE_2000HZ to 2_000
        )
        val purePresets = AlarmPreset.entries.filter { it.isPureSine }
        assertTrue("Expected at least 6 pure-sine presets (1 kHz + 5+ more), got ${purePresets.size}", purePresets.size >= 6)
        purePresets.forEach { preset ->
            val pcm = AlarmAndToneSynthesizer.generateSecuritySirenPcm(durationSec = 3, preset = preset)
            assertEquals("${preset.id} length", 3 * AlarmAndToneSynthesizer.SAMPLE_RATE_HZ, pcm.size)
            assertEquals("${preset.id} starts at 0", 0, pcm.first().toInt())
            assertEquals("${preset.id} ends at 0", 0, pcm.last().toInt())
            val maxAbs = pcm.maxOf { abs(it.toInt()) }
            assertTrue("${preset.id} peak $maxAbs out of range", maxAbs in 15_000..AlarmAndToneSynthesizer.MAX_PCM_PEAK)
            val avg = pcm.map { it.toDouble() }.average()
            assertTrue("${preset.id} DC offset too high: $avg", abs(avg) < 100.0)
            expectedHz[preset]?.let { hz ->
                var crossings = 0
                for (i in 8_001 until 16_000) {
                    if ((pcm[i - 1] < 0 && pcm[i] >= 0) || (pcm[i - 1] >= 0 && pcm[i] < 0)) crossings++
                }
                val expectedCrossings = hz * 2
                assertTrue(
                    "${preset.id} expected ~$expectedCrossings crossings/s, got $crossings",
                    abs(crossings - expectedCrossings) <= 30
                )
            }
        }
    }

    @Test
    fun detectionModelCatalog_hasUniqueHttpsOfficialModels() {
        val models = com.example.feature.surveillance.DetectionModelCatalog.models
        assertTrue("Expected multiple selectable models", models.size >= 4)
        assertEquals(models.size, models.map { it.id }.toSet().size)
        assertEquals(models.size, models.map { it.filename }.toSet().size)
        assertTrue(models.any { it.nominalSizeMb > 10f })
        models.forEach { spec ->
            assertTrue(spec.downloadUrl.startsWith("https://storage.googleapis.com/mediapipe-models/object_detector/"))
            assertTrue(spec.downloadUrl.endsWith(".tflite"))
            assertTrue(spec.detailText.isNotBlank())
            assertTrue(spec.minBytes > 0L)
        }
    }

    @Test
    fun buzzerPresets_haveContinuousPhaseSmoothEdgesAndNoDcOffset() {
        val klaxon = AlarmAndToneSynthesizer.generateSecuritySirenPcm(3, AlarmPreset.KLAXON_HILO)
        val wail = AlarmAndToneSynthesizer.generateSecuritySirenPcm(3, AlarmPreset.SECURITY_WAIL)
        val strobe = AlarmAndToneSynthesizer.generateSecuritySirenPcm(3, AlarmPreset.STROBE_ALERT)

        // Piezo Hi-Lo switch occurs at 260 ms (sample 2080): raised-cosine step fade must stay near zero
        val klaxonSwitchSample = 2_080
        assertTrue(
            "Piezo Hi-Lo switch boundary sample should be faded near zero, got ${klaxon[klaxonSwitchSample]}",
            abs(klaxon[klaxonSwitchSample].toInt()) < 400
        )
        assertTrue(
            "Piezo Hi-Lo pre-switch sample should be faded near zero, got ${klaxon[klaxonSwitchSample - 1]}",
            abs(klaxon[klaxonSwitchSample - 1].toInt()) < 400
        )

        // Piezo Beep triple-beep edges at 0 ms, 120 ms (960), 160 ms (1280), 280 ms (2240), 320 ms (2560), 440 ms (3520)
        listOf(0, 959, 1_280, 2_239, 2_560, 3_519).forEach { idx ->
            assertTrue(
                "Piezo Beep pulse edge sample $idx should be near zero, got ${strobe[idx]}",
                abs(strobe[idx].toInt()) < 500
            )
        }

        // All 3 buzzer presets must stay DC-balanced and free of full-scale click discontinuities
        listOf(
            AlarmPreset.KLAXON_HILO to klaxon,
            AlarmPreset.SECURITY_WAIL to wail,
            AlarmPreset.STROBE_ALERT to strobe
        ).forEach { (preset, pcm) ->
            val avg = pcm.map { it.toDouble() }.average()
            assertTrue("${preset.id} DC offset too high: $avg", abs(avg) < 250.0)
            val maxDelta = (1 until pcm.size).maxOf { abs(pcm[it].toInt() - pcm[it - 1].toInt()) }
            assertTrue(
                "${preset.id} max sample-to-sample jump $maxDelta exceeds safe buzzer slope",
                maxDelta < 36_000
            )
        }
    }

    @Test
    fun audioFramePacer_sendsPreBufferBurstThenSteady20msAndTracksWriteTime() {
        val intervalNs = 20_000_000L
        val burstNs = 5_000_000L
        var clockNs = 1_000_000_000L
        val sendTimes = mutableListOf<Long>()
        val stats = AudioFramePacer.runPacedFramesBlocking(
            totalFrames = 14, // 4 pre-buffer + 10 steady frames
            intervalNs = intervalNs,
            preBufferFrames = 4,
            preBufferIntervalNs = burstNs,
            nanoTime = { clockNs },
            parkNanos = { sleepNs -> clockNs += sleepNs },
            sendFrame = { idx ->
                sendTimes.add(clockNs)
                // Simulate 2 ms write spike on frame 6, 0.5 ms otherwise
                clockNs += if (idx == 6) 2_000_000L else 500_000L
                null
            }
        )
        assertNull(stats.error)
        assertEquals(14, stats.sentPkts)
        assertEquals(4, stats.preBufferSent)
        assertEquals(0, stats.lateFrames)
        assertEquals(0, stats.clampedStalls)
        assertTrue("Expected maxWriteMs >= 2.0, got ${stats.maxWriteMs}", stats.maxWriteMs >= 2.0)
        assertTrue("Expected avgWriteMs > 0.5, got ${stats.avgWriteMs}", stats.avgWriteMs > 0.5)
        // First 4 pre-buffer frames spaced 5 ms apart
        for (i in 1 until 4) {
            assertEquals("Pre-buffer frame $i spacing", burstNs, sendTimes[i] - sendTimes[i - 1])
        }
        // Steady frames after index 4 are spaced strictly 20 ms apart
        for (i in 5 until sendTimes.size) {
            assertEquals("Steady frame $i spacing", intervalNs, sendTimes[i] - sendTimes[i - 1])
        }
        assertEquals(20.0, stats.avgGapMs, 0.5)
        assertEquals(20.0, stats.maxGapMs, 2.0)
    }
}
