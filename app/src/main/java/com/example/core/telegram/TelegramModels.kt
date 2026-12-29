package com.example.core.telegram

import androidx.compose.runtime.Immutable

enum class VaultState {
    NOT_CONFIGURED,
    CONNECTED,
    AUTH_ERROR
}

@Immutable
data class BotIdentity(
    val id: Long,
    val username: String,
    val firstName: String
)

@Immutable
data class ChatSecurityAudit(
    val chatId: String,
    val title: String,
    val type: String,
    val isForum: Boolean,
    val isPrivateNoUsername: Boolean,
    val botStatus: String,
    val canManageTopics: Boolean,
    val canDeleteMessages: Boolean,
    val canPinMessages: Boolean,
    val passed: Boolean,
    val failures: List<String>,
    val pinnedMessageText: String? = null,
    val pinnedMessageId: Long = 0L
)

@Immutable
data class TelegramTopicInfo(
    val key: String,
    val title: String,
    val threadId: Long,
    val iconColor: Int
)

@Immutable
data class DetectedGroupCandidate(
    val chatId: String,
    val title: String,
    val type: String,
    val isForum: Boolean,
    val username: String?
)

@Immutable
data class ActiveBackupProgress(
    val isActive: Boolean = false,
    val isPaused: Boolean = false,
    val cameraName: String = "",
    val clipLabel: String = "",
    val stage: String = "Idle",
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val speedMbps: Float = 0f,
    val etaSeconds: Int = 0,
    val queueRemaining: Int = 0,
    val completedThisSession: Int = 0
)

@Immutable
data class TelegramHealthSnapshot(
    val vaultState: VaultState = VaultState.NOT_CONFIGURED,
    val botUsername: String = "",
    val botDisplayName: String = "",
    val maskedChatId: String = "",
    val lastPingMs: Long = 0L,
    val lastResponseCode: Int = 0,
    val lastOkEpochMs: Long = 0L,
    val lastError: String? = null,
    val requestsSent: Long = 0L,
    val responsesReceived: Long = 0L,
    val msgsInLastMinute: Int = 0,
    val queueCount: Int = 0,
    val stagingUsedMb: Float = 0f,
    val stagingCapMb: Int = 512,
    val protectContent: Boolean = true,
    val topicGeneralId: Long = 1L,
    val topicGroundFloorId: Long = 0L,
    val topicMainFloorId: Long = 0L,
    val pinnedStatusMsgId: Long = 0L,
    val lastBackupLabel: String = "No backups yet"
)

@Immutable
data class RecentVaultActivity(
    val id: String,
    val cameraName: String,
    val label: String,
    val sizeMb: Float,
    val messageId: Long,
    val threadId: Long,
    val chatId: String,
    val deepLink: String
)

@Immutable
data class TelegramSmokeTestReport(
    val passed: Boolean,
    val summary: String,
    val getMeLatencyMs: Long = 0L,
    val auditPassed: Boolean = false,
    val pingOk: Boolean = false,
    val statusCardUpdated: Boolean = false,
    val checkedAtEpochMs: Long = System.currentTimeMillis(),
    val details: List<String> = emptyList()
)
