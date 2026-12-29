package com.example.core.data.datastore

import com.example.core.protocol.StoredCameraCredentials
import kotlinx.serialization.Serializable

@Serializable
enum class UploadOrder(val label: String) {
    NEWEST_FIRST("Newest first"),
    OLDEST_FIRST("Oldest first"),
    EVENTS_FIRST("Events first")
}

@Serializable
enum class MediaTierMode(val tier: Int, val label: String) {
    TIER_0_LOCAL_ONLY(0, "Tier 0 • Local Only"),
    TIER_1_SMART_HYBRID(1, "Tier 1 • Smart Hybrid"),
    TIER_2_FULL_ARCHIVE(2, "Tier 2 • Full 2K Archive")
}

@Serializable
enum class DecoderMode(val label: String) {
    AUTO_HW_TO_SW("Auto HW→SW"),
    FORCE_SW("Force SW")
}

@Serializable
enum class SyncWindow(val label: String, val lookbackSec: Long) {
    LAST_24H("Last 24h", 86_400L),
    LAST_7D("Last 7d", 7L * 86_400L),
    ALL_SD("All SD", 0L)
}

@Serializable
data class MiCamPreferences(
    val onboardingCompleted: Boolean = false,
    val darkTheme: Boolean = false,
    val xiaomiEmail: String = "",
    val xiaomiUserId: String = "",
    val xiaomiCUserId: String = "",
    val xiaomiAuthToken: String = "",
    val xiaomiSsecurity: String = "",
    val xiaomiPassToken: String = "",
    val xiaomiDeviceId: String = "",
    val xiaomiRegion: String = "i2",
    val storedCameras: List<StoredCameraCredentials> = emptyList(),
    val profileName: String = "MiCam User",
    val telegramBotToken: String = "",
    val telegramChatId: String = "",
    val telegramVaultConnected: Boolean = false,
    val telegramBotId: Long = 0L,
    val telegramBotUsername: String = "",
    val telegramBotDisplayName: String = "",
    val telegramPinnedStatusMsgId: Long = 0L,
    val telegramProtectContent: Boolean = true,
    val telegramStagingCapMb: Int = 512,
    val telegramLastAuthError: String = "",
    val topicGeneralId: Long = 1L,
    val topicGroundFloorId: Long = 0L,
    val topicMainFloorId: Long = 0L,
    val autoPipOnHome: Boolean = true,
    val retentionMonths: Int = 3,
    val uploadOrder: UploadOrder = UploadOrder.NEWEST_FIRST,
    val rdt5ThumbEnabled: Boolean = true,
    val stagingCapMb: Int = 512,
    val mediaTierMode: MediaTierMode = MediaTierMode.TIER_1_SMART_HYBRID,
    val autoSyncTelegram: Boolean = true,
    val decoderMode: DecoderMode = DecoderMode.AUTO_HW_TO_SW,
    val pttTapToTalk: Boolean = false,
    val labsMuteChime: Boolean = false,
    val alarmPresetId: String = "klaxon_hilo",
    val customAlarmFileName: String = "",
    val customAlarmDurationSec: Float = 0f,
    val telegramSyncWindow: SyncWindow = SyncWindow.LAST_24H,
    // ---- Home Surveillance & Free-Tier Gemini Preferences ----
    val geminiApiKey: String = "",
    val geminiModel: String = "gemini-3.5-flash-lite",
    val geminiDailyRpdCap: Int = 20,
    val geminiMinSpacingSec: Int = 15,
    val geminiUsageCount: Int = 0,
    val geminiUsageWindowKey: String = "",
    val geminiLastQuotaError: String = "",
    val geminiAutoTagEnabled: Boolean = false,
    val geminiAutoTagPersonOnly: Boolean = true,
    val geminiAutoTagCooldownSec: Int = 60,
    val geminiDailyDigestEnabled: Boolean = false,
    val geminiHourlyDigestEnabled: Boolean = false,
    val geminiDailyDigestHourIst: Int = 21,
    val geminiDailyDigestMinuteIst: Int = 0,
    val survGroundEnabled: Boolean = true,
    val survMainEnabled: Boolean = true,
    val survConfidenceThreshold: Float = 0.45f,
    val survCooldownSec: Int = 25,
    val survLoiteringEnabled: Boolean = true,
    val survLoiteringSec: Int = 30,
    val survRetentionDays: Int = 7,
    val survShowBoxes: Boolean = true,
    val survTelegramForward: Boolean = false,
    val survMotionSensitivity: Float = 0.55f,
    val survZoneMasksJson: String = "{}",
    val survZoneAliasesJson: String = "{}",
    val survCocoCategoriesJson: String = "[\"PEOPLE\",\"PETS\",\"VEHICLES\",\"BAGS\"]",
    val survModelId: String = "efficientdet_lite0_int8",
    // ---- Stable In-App Updater (public-repo first; optional Tink-encrypted PAT) ----
    val updaterRepoSlug: String = "shbhmprdhi/MiCam",
    val updaterAutoCheck: Boolean = true,
    val updaterSkippedVersionCode: Long = 0L,
    val updaterLastCheckMs: Long = 0L,
    val updaterEtag: String = "",
    val updaterPat: String = ""
)
