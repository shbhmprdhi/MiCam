package com.example.core.labs

import kotlinx.serialization.Serializable

@Serializable
enum class LabTestStatus {
    NOT_RUN,
    RUNNING,
    PASS,
    FAIL,
    INCONCLUSIVE,
    SKIPPED
}

enum class LabModuleId(val code: String, val title: String, val subtitle: String) {
    M1("M1", "App Startup & Stream Switching", "TTID/TTFD, Dual 360p stability, 360p↔2K switch & visual sanity"),
    M2("M2", "Split Networking & Recovery", "wlan1 + upstream concurrency, CS2 RTT & Android 16 reachability"),
    M3("M3", "MediaCodec & Thermal Soak", "HW vs SW 2K decode soak, thermal status & RAM/native heap delta"),
    M4("M4", "RDT SD Card Retrieval", "RDT 6 index, RDT 5 thumbnails, RDT 1 MP4 audit & ExoPlayer check"),
    M5("M5", "Controls, PTZ, Audio & Vault", "miIO UDP 54321 RTT, PTZ 0x112→0x113, PCMA8 & Telegram Vault test"),
    M6("M6", "First-IDR & Recovery", "5 cycles per camera + HW vs SW A/B green-frame audit")
}

data class LabSubTestSpec(
    val id: String,
    val moduleId: LabModuleId,
    val title: String,
    val description: String,
    val isManualPrompt: Boolean = false
)

@Serializable
data class LabSubTestResult(
    val id: String,
    val moduleCode: String,
    val title: String,
    val status: LabTestStatus = LabTestStatus.NOT_RUN,
    val elapsedMs: Long = 0L,
    val summary: String = "",
    val detail: String = "",
    val manualNote: String? = null,
    val metrics: Map<String, String> = emptyMap(),
    val finishedAtEpochMs: Long = 0L
)

data class ManualPromptState(
    val testId: String,
    val title: String,
    val instruction: String,
    val hint: String = ""
)

enum class ManualPromptVerdict {
    PASS,
    FAIL,
    SKIP
}

data class ManualPromptResponse(
    val verdict: ManualPromptVerdict,
    val note: String
)

@Serializable
data class LabLiveTelemetry(
    val cs2RttMs: Int = 0,
    val bitrateKbps: Float = 0f,
    val frameDropPct: Float = 0f,
    val uiJankPct: Float = 0f,
    val uiSlowFrames: Long = 0L,
    val uiTotalFrames: Long = 0L,
    val appRamPssMb: Float = 0f,
    val nativeHeapMb: Float = 0f,
    val dalvikHeapMb: Float = 0f,
    val thermalStatus: String = "NOMINAL",
    val activeDecoder: String = "--",
    val liveFps: Float = 0f,
    val softApSubnet: String = "--",
    val upstreamLabel: String = "--",
    val cs2DroppedPackets: Long = 0L,
    val cs2ReorderedPackets: Long = 0L,
    val idrGatePFrameDrops: Long = 0L,
    val greenFrameDetections: Int = 0,
    val codecExceptions: Int = 0,
    val lastIdrWaitMs: Long = 0L,
    val gopDurationSec: Float = 0f
)

@Serializable
data class LabRunReport(
    val runId: String,
    val startedAtIso: String,
    val finishedAtIso: String,
    val durationMs: Long,
    val aborted: Boolean,
    val soakDurationSec: Int,
    val passCount: Int,
    val failCount: Int,
    val inconclusiveCount: Int = 0,
    val skippedCount: Int,
    val notRunCount: Int,
    val subTestResults: List<LabSubTestResult>,
    val finalTelemetry: LabLiveTelemetry,
    val bottlenecks: List<String>
)

data class LabsUiState(
    val isRunning: Boolean = false,
    val selectedTestIds: Set<String> = LabsCatalog.allTestIds,
    val expandedModules: Set<LabModuleId> = setOf(LabModuleId.M1, LabModuleId.M4),
    val soakDurationSec: Int = 60,
    val resultsByTestId: Map<String, LabSubTestResult> = emptyMap(),
    val currentStepIndex: Int = 0,
    val totalSteps: Int = 0,
    val currentTestId: String? = null,
    val currentStatusLine: String = "Select modules and tap START TEST",
    val elapsedMs: Long = 0L,
    val liveTelemetry: LabLiveTelemetry = LabLiveTelemetry(),
    val manualPrompt: ManualPromptState? = null,
    val manualQueueIndex: Int = 0,
    val manualQueueTotal: Int = 0,
    val muteChime: Boolean = false,
    val lastReport: LabRunReport? = null,
    val lastReportText: String? = null,
    val lastExportPath: String? = null,
    val exportFeedback: String? = null,
    val isExporting: Boolean = false
)

object LabsCatalog {
    val subTests: List<LabSubTestSpec> = listOf(
        // M1
        LabSubTestSpec("M1.1", LabModuleId.M1, "Startup Perf Snapshot", "TTID, TTFD, Tink decrypt ms & Dual 360p TTFF"),
        LabSubTestSpec("M1.2", LabModuleId.M1, "Dual 360p Home Stability", "15s live FPS, drop % & 90Hz JankStats UI smoothness"),
        LabSubTestSpec("M1.3", LabModuleId.M1, "360p ↔ 2K Switch Latency", "Measure SPS + first rendered frame on both cameras"),
        LabSubTestSpec("M1.4", LabModuleId.M1, "Visual Sanity Check", "Confirm clean colour image & zero green screen", isManualPrompt = true),
        // M2
        LabSubTestSpec("M2.1", LabModuleId.M2, "SoftAP + Upstream Concurrency", "Verify wlan1 SoftAP & validated upstream stay live"),
        LabSubTestSpec("M2.2", LabModuleId.M2, "CS2 RTT & Ticket Reconnect", "Audit RTT/drops/reorders & cached-ticket reconnect ms"),
        LabSubTestSpec("M2.3", LabModuleId.M2, "Local Network Socket Check", "Verify Android 16 RESTRICT_LOCAL_NETWORK reachability"),
        // M3
        LabSubTestSpec("M3.1", LabModuleId.M3, "HW vs SW 2K Decode Check", "Automated HW vs Force SW comparison + configurable 2K soak"),
        LabSubTestSpec("M3.2", LabModuleId.M3, "Thermal & Heap Delta", "PowerManager thermal status + PSS/native heap delta"),
        // M4
        LabSubTestSpec("M4.1", LabModuleId.M4, "RDT 6 Timeline Audit", "Full index on both cameras, date span & >90s gaps"),
        LabSubTestSpec("M4.2", LabModuleId.M4, "RDT 5 Thumbnail Burst", "Pull 5 JPEGs (recent+oldest), SOI/EOI & latency"),
        LabSubTestSpec("M4.3", LabModuleId.M4, "RDT 1 MP4 Integrity", "2 clips to staging, SHA-256, ISO BMFF & uptime check"),
        LabSubTestSpec("M4.4", LabModuleId.M4, "ExoPlayer Playback Check", "Prepare MP4, seek 00:30, 1x/4x & A/V sync prompt", isManualPrompt = true),
        // M5
        LabSubTestSpec("M5.1", LabModuleId.M5, "miIO RTT & SD Health", "Local UDP 54321 RTT + read-only SIID 4 verification"),
        LabSubTestSpec("M5.2", LabModuleId.M5, "PTZ 0x112 → 0x113 ACK", "Move & return latency check with visual confirm", isManualPrompt = true),
        LabSubTestSpec("M5.3", LabModuleId.M5, "PCMA8 & Mic Screech Check", "ITU-T 0x0000→0xD5 self-test & silent PCM peak audit"),
        LabSubTestSpec("M5.4", LabModuleId.M5, "Telegram Vault Smoke Test", "Safe HTTPS getMe, private supergroup audit & topic ping"),
        // M6
        LabSubTestSpec("M6.1", LabModuleId.M6, "First-IDR & Recovery", "5 cycles/cam (cold, 360p→2K→360p, detach) + HW vs SW A/B")
    )

    val allTestIds: Set<String> = subTests.map { it.id }.toSet()

    fun testsForModule(moduleId: LabModuleId): List<LabSubTestSpec> =
        subTests.filter { it.moduleId == moduleId }
}
