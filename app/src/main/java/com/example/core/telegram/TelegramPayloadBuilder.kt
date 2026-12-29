package com.example.core.telegram

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

@Serializable
data class VaultRecoveryManifest(
    val schema: Int = 1,
    val app: String = "MiCam",
    val chatId: String,
    val topicGroundFloorId: Long,
    val topicMainFloorId: Long,
    val pinnedStatusMsgId: Long = 0L,
    val protectContent: Boolean = true,
    val updatedAtEpochSec: Long
)

data class ChatAuditInput(
    val chatId: String,
    val type: String,
    val isForum: Boolean,
    val username: String?,
    val botStatus: String,
    val canManageTopics: Boolean,
    val canDeleteMessages: Boolean,
    val canPinMessages: Boolean
)

data class ChatAuditValidation(
    val passed: Boolean,
    val isSupergroup: Boolean,
    val isForum: Boolean,
    val isPrivateNoUsername: Boolean,
    val isAdminWithPerms: Boolean,
    val failures: List<String>
)

/**
 * Pure-Kotlin Telegram payload formatter, validator, and recovery manifest codec.
 * Plain-text captions/status cards ONLY (NO `parse_mode`, NO `reply_to_message_id` quirks).
 */
object TelegramPayloadBuilder {

    const val GENERAL_TOPIC_THREAD_ID = 1L
    private val IST_TZ = TimeZone.getTimeZone("Asia/Kolkata")
    private val manifestJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun formatBackupLabel(cameraName: String, startEpochSec: Long, endEpochSec: Long): String {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = IST_TZ }
        val timeFmt = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = IST_TZ }
        val startDate = Date(startEpochSec * 1_000L)
        val endDate = Date(endEpochSec * 1_000L)
        val safeName = cameraName.trim().ifBlank { "Camera" }
        return "$safeName • ${dateFmt.format(startDate)} • ${timeFmt.format(startDate)}–${timeFmt.format(endDate)} IST"
    }

    fun formatVideoCaption(
        cameraName: String,
        startEpochSec: Long,
        endEpochSec: Long,
        sizeBytes: Long,
        sha256Hex: String,
        codecTag: String = "hevc"
    ): String {
        val mb = sizeBytes.toDouble() / (1024.0 * 1024.0)
        val shortHash = sha256Hex.take(12).ifBlank { "n/a" }
        val raw = buildString {
            appendLine(formatBackupLabel(cameraName, startEpochSec, endEpochSec))
            append("Size: ${"%.2f".format(Locale.US, mb)} MB | Codec: $codecTag | SHA256: $shortHash")
        }
        return if (raw.length <= TelegramRateLimiter.MAX_CAPTION_LENGTH) raw
        else raw.take(TelegramRateLimiter.MAX_CAPTION_LENGTH - 1) + "…"
    }

    fun buildStatusCardText(
        botUsername: String,
        isConnected: Boolean,
        uploadedCount: Int,
        pendingCount: Int,
        stagingUsedMb: Float,
        stagingCapMb: Int,
        lastUploadedLabel: String?,
        protectContent: Boolean,
        updatedEpochSec: Long
    ): String {
        val stampFmt = SimpleDateFormat("yyyy-MM-dd HH:mm 'IST'", Locale.US).apply { timeZone = IST_TZ }
        val stateWord = if (isConnected) "Connected" else "Attention required"
        return buildString {
            appendLine("MiCam Private Vault Status")
            appendLine("State: $stateWord (@${botUsername.trimStart('@').ifBlank { "bot" }})")
            appendLine("Uploaded: $uploadedCount | Queue: $pendingCount")
            appendLine("Staging: ${"%.1f".format(Locale.US, stagingUsedMb)} / $stagingCapMb MB")
            appendLine("Content Protection: ${if (protectContent) "ON" else "OFF"}")
            if (!lastUploadedLabel.isNullOrBlank()) {
                appendLine("Latest: $lastUploadedLabel")
            }
            append("Updated: ${stampFmt.format(Date(updatedEpochSec * 1_000L))}")
        }.take(TelegramRateLimiter.MAX_CAPTION_LENGTH)
    }

    fun buildRecoveryManifestJson(manifest: VaultRecoveryManifest): String =
        manifestJson.encodeToString(manifest)

    fun parseRecoveryManifestJson(text: String): VaultRecoveryManifest? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching {
            manifestJson.decodeFromString(VaultRecoveryManifest.serializer(), text.substring(start, end + 1))
        }.getOrNull()
    }

    fun validateTargetChat(input: ChatAuditInput): ChatAuditValidation {
        val failures = mutableListOf<String>()
        val isSupergroup = input.type.equals("supergroup", ignoreCase = true)
        if (!isSupergroup) {
            failures.add("Group must be a supergroup (currently '${input.type.ifBlank { "unknown" }}').")
        }
        if (!input.isForum) {
            failures.add("Topics (Forum mode) must be enabled in group settings.")
        }
        val isPrivateNoUsername = input.username.isNullOrBlank()
        if (!isPrivateNoUsername) {
            failures.add("Group must be private with NO public @username.")
        }
        val isAdminRole = input.botStatus.equals("administrator", ignoreCase = true) ||
            input.botStatus.equals("creator", ignoreCase = true)
        val hasPerms = isAdminRole && (
            input.botStatus.equals("creator", ignoreCase = true) ||
                (input.canManageTopics && input.canDeleteMessages && input.canPinMessages)
            )
        if (!isAdminRole) {
            failures.add("Bot must be promoted to Administrator in this group.")
        } else if (!hasPerms) {
            val missing = mutableListOf<String>()
            if (!input.canManageTopics) missing.add("Manage Topics")
            if (!input.canDeleteMessages) missing.add("Delete Messages")
            if (!input.canPinMessages) missing.add("Pin Messages")
            failures.add("Missing bot admin permissions: ${missing.joinToString(", ")}.")
        }

        return ChatAuditValidation(
            passed = failures.isEmpty(),
            isSupergroup = isSupergroup,
            isForum = input.isForum,
            isPrivateNoUsername = isPrivateNoUsername,
            isAdminWithPerms = hasPerms,
            failures = failures
        )
    }

    /**
     * Hard safety rule: NEVER upload videos into Topic 1 (`# General`).
     */
    fun assertAllowedVideoTopic(threadId: Long) {
        require(threadId > GENERAL_TOPIC_THREAD_ID) {
            "Video uploads to # General (threadId=$GENERAL_TOPIC_THREAD_ID) are strictly blocked; use a camera topic."
        }
    }

    fun buildTopicDeepLink(chatId: String, threadId: Long): String {
        val bareId = chatId.trim().removePrefix("-100").removePrefix("-")
        return "https://t.me/c/$bareId/$threadId"
    }

    fun buildMessageDeepLink(chatId: String, threadId: Long, messageId: Long): String {
        val bareId = chatId.trim().removePrefix("-100").removePrefix("-")
        return if (threadId > 0L) "https://t.me/c/$bareId/$threadId/$messageId"
        else "https://t.me/c/$bareId/$messageId"
    }

    fun isValidChatId(chatId: String): Boolean {
        val trimmed = chatId.trim()
        return trimmed.startsWith("-100") && trimmed.length >= 10 && trimmed.drop(1).all { it.isDigit() }
    }
}
