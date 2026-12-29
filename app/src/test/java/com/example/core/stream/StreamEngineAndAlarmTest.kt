package com.example.core.stream

import com.example.core.protocol.MissWireCodec
import com.example.core.protocol.formatTitleCaseCameraName
import com.example.feature.timeline.TimelineFormatters
import com.example.feature.timeline.TimelineSourceTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
            codec = 1024,
            timestampMs = ts,
            seq = seq
        )
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(188, bb.getInt(0))
        assertEquals(ts.toInt(), bb.getInt(8))
        assertEquals(seq, bb.getInt(12))
        assertEquals(ts, bb.getLong(16))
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
