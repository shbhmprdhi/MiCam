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

        // Strobe Alert double-pulse must contain explicit silent pause segments between pulses
        val strobePcm = AlarmAndToneSynthesizer.generateSecuritySirenPcm(durationSec = 3, preset = AlarmPreset.STROBE_ALERT)
        val pauseSample = (260 * AlarmAndToneSynthesizer.SAMPLE_RATE_HZ) / 1000
        assertEquals("Strobe Alert gap should be silent", 0, strobePcm[pauseSample].toInt())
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
}
