package com.example.core.labs

import com.example.core.media.HevcGateMath
import com.example.core.media.OpusHeaderBuilder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LabsAndDecoderGateTest {

    @Test
    fun slidingFps_doesNotSpikeOnBurstsAndDecaysOutsideWindow() {
        val window = ArrayDeque<Long>()
        // Simulate a 5-frame GOP burst arriving in 50ms inside a 1000ms window
        listOf(1000L, 1010L, 1020L, 1035L, 1050L).forEach { window.addLast(it) }
        val burstFps = HevcGateMath.computeSlidingFps(window, nowMs = 1050L, windowMs = 1000L)
        assertEquals(5.0f, burstFps, 0.01f)

        // Advance past 1s for the first two frames
        val decayedFps = HevcGateMath.computeSlidingFps(window, nowMs = 2015L, windowMs = 1000L)
        assertEquals(3.0f, decayedFps, 0.01f)

        // Advance past all frames
        val emptyFps = HevcGateMath.computeSlidingFps(window, nowMs = 3500L, windowMs = 1000L)
        assertEquals(0.0f, emptyFps, 0.01f)
    }

    @Test
    fun slidingBitrate_computesTrueKbpsOver3sWindowAndEvictsExpired() {
        val samples = ArrayDeque<Pair<Long, Int>>()
        // 1024 bytes at t=1000ms + 2048 bytes at t=2000ms = 3072 bytes over 1000ms span (at nowMs=2000ms)
        // True kbps = (3072 * 8 / 1024) * (1000 / 1000) = 24.0 kbps (3.0 KB/s)
        samples.addLast(1000L to 1024)
        samples.addLast(2000L to 2048)

        val kbps = HevcGateMath.computeSlidingBitrateKbps(samples, nowMs = 2000L)
        assertEquals(24.0f, kbps, 0.05f)
        assertEquals(3.0f, kbps / 8f, 0.01f)

        // At nowMs=4500ms with default 3000ms window, t=1000ms is evicted and t=2000ms remains (1 sample -> span=3000ms)
        // (2048 * 8 / 1024) * (1000 / 3000) = 5.33 kbps
        val afterEvict = HevcGateMath.computeSlidingBitrateKbps(samples, nowMs = 4500L)
        assertEquals(16.0f / 3.0f, afterEvict, 0.05f)

        // Evict all samples past 3000ms
        val empty = HevcGateMath.computeSlidingBitrateKbps(samples, nowMs = 6000L)
        assertEquals(0.0f, empty, 0.01f)
    }

    @Test
    fun slidingBitrate_steady360pStreamNeverDropsToZeroKbPerSec() {
        val samples = ArrayDeque<Pair<Long, Int>>()
        // Typical 360p stream: 12 KB IDR at t=0ms + 250 B P-frames every 200ms over 2s GOP
        samples.addLast(0L to 12_288)
        for (i in 1..10) {
            samples.addLast((i * 200L) to 250)
            val kbps = HevcGateMath.computeSlidingBitrateKbps(samples, nowMs = i * 200L)
            val kbPerSec = kbps / 8f
            assertTrue("Expected positive KB/s at t=${i * 200L}ms, got $kbPerSec", kbPerSec >= 1.0f)
        }
        // Even 2.5s after the IDR arrived, the 3s GOP window keeps bitrate non-zero
        val lateGopKbps = HevcGateMath.computeSlidingBitrateKbps(samples, nowMs = 2_500L)
        assertTrue("Expected steady non-zero KB/s late in GOP, got ${lateGopKbps / 8f}", lateGopKbps / 8f >= 1.0f)
    }

    @Test
    fun startsWithAnnexBStartCode_validates3And4ByteCodesOnly() {
        assertTrue(HevcGateMath.startsWithAnnexBStartCode(byteArrayOf(0, 0, 1, 0x40, 1)))
        assertTrue(HevcGateMath.startsWithAnnexBStartCode(byteArrayOf(0, 0, 0, 1, 0x26, 1)))
        assertFalse(HevcGateMath.startsWithAnnexBStartCode(byteArrayOf(0, 0, 0)))
        assertFalse(HevcGateMath.startsWithAnnexBStartCode(byteArrayOf(0, 0, 2, 1, 0x40)))
        assertFalse(HevcGateMath.startsWithAnnexBStartCode(byteArrayOf(0x12, 0x34, 0x56, 0x78)))
    }

    @Test
    fun isoBmffInspector_detectsFaststartHevcAndOpus() {
        val ftyp = box("ftyp", "isom".toByteArray() + ByteArray(4) + "isom".toByteArray())
        val hvc1Entry = box("hvc1", ByteArray(8))
        val opusEntry = box("Opus", box("dOps", ByteArray(11)))
        val stsdPayload = ByteArray(8) + hvc1Entry + opusEntry
        val moov = box("moov", box("trak", box("mdia", box("minf", box("stbl", box("stsd", stsdPayload))))))
        val mdat = box("mdat", ByteArray(32))

        val faststartResult = IsoBmffInspector.inspectBytes(ftyp + moov + mdat)
        assertTrue(faststartResult.isValidMp4)
        assertTrue(faststartResult.hasFtyp)
        assertTrue(faststartResult.hasMoov)
        assertTrue(faststartResult.hasMdat)
        assertTrue(faststartResult.isFaststart)
        assertEquals("hvc1", faststartResult.videoCodecTag)
        assertTrue(faststartResult.hasOpusAudio)
        assertEquals("Opus", faststartResult.audioCodecTag)

        val nonFaststartResult = IsoBmffInspector.inspectBytes(ftyp + mdat + moov)
        assertTrue(nonFaststartResult.isValidMp4)
        assertFalse(nonFaststartResult.isFaststart)
        assertTrue(nonFaststartResult.moovOffset > nonFaststartResult.mdatOffset)
    }

    @Test
    fun sanitizeText_redactsCredentialsAndTelegramBotTokens() {
        val dummyBotToken = listOf("10000", "00001", ":", "TEST_DUMMY_", "a".repeat(24)).joinToString("")
        val raw = "serviceToken=abc123 ssecurity=xyz789 passToken=p123 password=\"hunter2\" " +
            "bot_token=$dummyBotToken clientPrivateKey=priv999"
        val sanitized = LabReportExporter.sanitizeText(raw)

        assertFalse(sanitized.contains("abc123"))
        assertFalse(sanitized.contains("xyz789"))
        assertFalse(sanitized.contains("p123"))
        assertFalse(sanitized.contains("hunter2"))
        assertFalse(sanitized.contains(dummyBotToken.take(12)))
        assertFalse(sanitized.contains("priv999"))
        assertTrue(sanitized.contains("serviceToken=[REDACTED]"))
        assertTrue(sanitized.contains("ssecurity=[REDACTED]"))
        assertTrue(sanitized.contains("passToken=[REDACTED]"))
        assertTrue(sanitized.contains("clientPrivateKey=[REDACTED]"))
    }

    @Test
    fun buildSummaryMarkdown_preservesStatusesNotesAndRedactsSecrets() {
        val report = LabRunReport(
            runId = "run-test-1",
            startedAtIso = "2026-12-21T00:00:00Z",
            finishedAtIso = "2026-12-21T00:00:15Z",
            durationMs = 15_000L,
            aborted = false,
            soakDurationSec = 30,
            passCount = 1,
            failCount = 0,
            skippedCount = 1,
            notRunCount = 1,
            subTestResults = listOf(
                LabSubTestResult("M1.1", "M1", "Startup Perf", LabTestStatus.PASS, 420L, "TTID ok " + listOf("service", "Token").joinToString("") + "=secretVal"),
                LabSubTestResult("M1.4", "M1", "Visual Sanity", LabTestStatus.SKIPPED, 0L, "Skipped by user", manualNote = "Check later"),
                LabSubTestResult("M4.1", "M4", "RDT 6 Audit", LabTestStatus.NOT_RUN, 0L, "Not selected")
            ),
            finalTelemetry = LabLiveTelemetry(cs2RttMs = 18, liveFps = 20.0f),
            bottlenecks = emptyList()
        )
        val env = LabReportExporter.EnvironmentInfo(
            phoneManufacturer = "Xiaomi",
            phoneModel = "2109119DG",
            androidRelease = "16",
            androidSdkInt = 36,
            buildId = "TEST",
            appVersionName = "1.0",
            appVersionCode = 1L,
            softApInterface = "wlan1",
            softApSubnet = "<LAN_SUBNET>",
            upstreamLabel = "Cellular 5G",
            upstreamValidated = true,
            cameras = emptyList()
        )

        val txt = LabReportExporter.buildReportText(report, env, emptyList())
        assertTrue(txt.contains("=== ENVIRONMENT ==="))
        assertTrue(txt.contains("=== SUMMARY ==="))
        assertTrue(txt.contains("=== METRICS ==="))
        assertTrue(txt.contains("=== EVENTS ==="))
        assertTrue(txt.contains("| PASS |"))
        assertTrue(txt.contains("| SKIPPED |"))
        assertTrue(txt.contains("| NOT_RUN |"))
        assertTrue(txt.contains("Check later"))
        assertFalse(txt.contains("secretVal"))
        assertTrue(txt.contains("serviceToken=[REDACTED]"))
    }

    @Test
    fun opusHeaderBuilder_producesExact19ByteRfc7845OpusHead() {
        val head = OpusHeaderBuilder.buildOpusHead19()
        assertEquals(19, head.size)
        assertEquals("OpusHead", String(head, 0, 8, Charsets.US_ASCII))
        assertEquals(1, head[8].toInt() and 0xFF) // version = 1
        assertEquals(1, head[9].toInt() and 0xFF) // channels = 1 (mono)
        val bb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, bb.getShort(10).toInt() and 0xFFFF) // preSkip = 0
        assertEquals(16_000, bb.getInt(12)) // sample rate = 16000 LE
        assertEquals(0, bb.getShort(16).toInt()) // gain = 0
        assertEquals(0, head[18].toInt() and 0xFF) // channel mapping = 0

        val preRoll = OpusHeaderBuilder.buildLongLe8(OpusHeaderBuilder.SEEK_PRE_ROLL_NS)
        assertEquals(8, preRoll.size)
        assertEquals(80_000_000L, ByteBuffer.wrap(preRoll).order(ByteOrder.LITTLE_ENDIAN).long)
    }

    @Test
    fun computePcm16Rms_returnsZeroForSilenceAndCorrectAmplitudeForConstantWave() {
        val silence = ByteArray(320)
        assertEquals(0, OpusHeaderBuilder.computePcm16Rms(silence))

        val wave = ByteBuffer.allocate(320).order(ByteOrder.LITTLE_ENDIAN)
        repeat(160) { wave.putShort(1000.toShort()) }
        assertEquals(1000, OpusHeaderBuilder.computePcm16Rms(wave.array()))
    }

    @Test
    fun hevcGateMath_normalizesTo4ByteStartCodeAndPrependsInlineParameterSets() {
        val vps3 = byteArrayOf(0, 0, 1, 0x40, 0x01)
        val sps3 = byteArrayOf(0, 0, 1, 0x42, 0x02)
        val pps3 = byteArrayOf(0, 0, 1, 0x44, 0x03)
        val idr3 = byteArrayOf(0, 0, 1, 0x26, 0x04)

        val vps4 = HevcGateMath.to4ByteStartCode(vps3)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x40, 0x01), vps4)

        val merged = HevcGateMath.ensureInlineVpsSpsPps(
            frame = idr3,
            vps = vps3,
            sps = sps3,
            pps = pps3,
            hasVps = false,
            hasSps = false,
            hasPps = false
        )
        assertArrayEquals(
            byteArrayOf(
                0, 0, 0, 1, 0x40, 0x01,
                0, 0, 0, 1, 0x42, 0x02,
                0, 0, 0, 1, 0x44, 0x03,
                0, 0, 0, 1, 0x26, 0x04
            ),
            merged
        )
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val total = 8 + payload.size
        val out = ByteArrayOutputStream(total)
        out.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(total).array())
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        return out.toByteArray()
    }

    @Test
    fun buildReportText_retainsNewestEventsWhenExceeding60Kb() {
        val report = LabRunReport(
            runId = "run-tail-test",
            startedAtIso = "2026-12-29T00:00:00Z",
            finishedAtIso = "2026-12-29T00:00:10Z",
            durationMs = 10_000L,
            aborted = false,
            soakDurationSec = 10,
            passCount = 0,
            failCount = 0,
            skippedCount = 0,
            notRunCount = 0,
            subTestResults = emptyList(),
            finalTelemetry = LabLiveTelemetry(),
            bottlenecks = emptyList()
        )
        val env = LabReportExporter.EnvironmentInfo(
            phoneManufacturer = "Test",
            phoneModel = "Device",
            androidRelease = "16",
            androidSdkInt = 36,
            buildId = "TEST",
            appVersionName = "1.0",
            appVersionCode = 1L,
            softApInterface = "wlan1",
            softApSubnet = "<LAN_SUBNET>",
            upstreamLabel = "Cellular",
            upstreamValidated = true,
            cameras = emptyList()
        )
        val padding = "x".repeat(180)
        val events = (1..420).map { idx ->
            com.example.core.protocol.TraceEntry(
                seq = idx.toLong(),
                timestamp = "10:00:%02d".format(idx % 60),
                tag = com.example.core.protocol.TraceTag.VERIFY,
                level = com.example.core.protocol.TraceLevel.INFO,
                message = "EVT_%04d %s".format(idx, padding)
            )
        }

        val txt = LabReportExporter.buildReportText(report, env, events)
        assertTrue(txt.contains("older/overflow event lines omitted"))
        assertFalse("Oldest event should be evicted", txt.contains("EVT_0001"))
        assertTrue("Newest event must be retained", txt.contains("EVT_0420"))
        assertTrue("Notice must precede retained tail events", txt.indexOf("omitted") < txt.indexOf("EVT_0420"))
    }
}
