package com.example.core.telegram

import com.example.core.data.datastore.MiCamPreferences
import com.example.core.data.datastore.SecureCredentialsStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Encrypted credential & metadata store for the Telegram Vault, backed strictly by
 * Tink StreamingAead + Android Keystore via [SecureCredentialsStore].
 */
class TelegramVaultStore(
    private val credentialsStore: SecureCredentialsStore
) {
    val preferencesFlow: Flow<MiCamPreferences> = credentialsStore.preferences

    val vaultStateFlow: Flow<VaultState> = credentialsStore.preferences.map { prefs ->
        resolveVaultState(prefs)
    }

    fun resolveVaultState(prefs: MiCamPreferences): VaultState {
        val hasToken = prefs.telegramBotToken.isNotBlank()
        val hasChat = TelegramPayloadBuilder.isValidChatId(prefs.telegramChatId)
        return when {
            !prefs.telegramVaultConnected || !hasToken || !hasChat -> VaultState.NOT_CONFIGURED
            prefs.telegramLastAuthError.isNotBlank() -> VaultState.AUTH_ERROR
            else -> VaultState.CONNECTED
        }
    }

    suspend fun currentPrefs(): MiCamPreferences {
        com.example.core.data.BootGate.auditTelegramCall()
        return credentialsStore.prewarm()
    }

    suspend fun saveConnectedVault(
        botToken: String,
        botIdentity: BotIdentity,
        chatId: String,
        topicGeneralId: Long,
        topicGroundFloorId: Long,
        topicMainFloorId: Long,
        pinnedStatusMsgId: Long,
        protectContent: Boolean,
        stagingCapMb: Int
    ) {
        credentialsStore.update { prefs ->
            prefs.copy(
                telegramBotToken = botToken.trim(),
                telegramBotId = botIdentity.id,
                telegramBotUsername = botIdentity.username,
                telegramBotDisplayName = botIdentity.firstName,
                telegramChatId = chatId.trim(),
                telegramVaultConnected = true,
                telegramPinnedStatusMsgId = pinnedStatusMsgId,
                telegramProtectContent = protectContent,
                telegramStagingCapMb = stagingCapMb.coerceIn(128, 1024),
                telegramLastAuthError = "",
                topicGeneralId = topicGeneralId,
                topicGroundFloorId = topicGroundFloorId,
                topicMainFloorId = topicMainFloorId
            )
        }
    }

    suspend fun updateSettings(
        protectContent: Boolean? = null,
        stagingCapMb: Int? = null,
        autoSyncTelegram: Boolean? = null,
        pinnedStatusMsgId: Long? = null,
        syncWindow: com.example.core.data.datastore.SyncWindow? = null
    ) {
        credentialsStore.update { prefs ->
            prefs.copy(
                telegramProtectContent = protectContent ?: prefs.telegramProtectContent,
                telegramStagingCapMb = stagingCapMb?.coerceIn(128, 1024) ?: prefs.telegramStagingCapMb,
                autoSyncTelegram = autoSyncTelegram ?: prefs.autoSyncTelegram,
                telegramPinnedStatusMsgId = pinnedStatusMsgId ?: prefs.telegramPinnedStatusMsgId,
                telegramSyncWindow = syncWindow ?: prefs.telegramSyncWindow
            )
        }
    }

    suspend fun markAuthError(safeError: String) {
        val redacted = TelegramRedactor.sanitize(safeError)
        credentialsStore.update { prefs ->
            prefs.copy(telegramLastAuthError = redacted)
        }
    }

    suspend fun clearAuthError() {
        credentialsStore.update { prefs ->
            prefs.copy(telegramLastAuthError = "")
        }
    }

    suspend fun wipeBotTokenAndDisconnect() {
        credentialsStore.update { prefs ->
            prefs.copy(
                telegramBotToken = "",
                telegramChatId = "",
                telegramVaultConnected = false,
                telegramBotId = 0L,
                telegramBotUsername = "",
                telegramBotDisplayName = "",
                telegramPinnedStatusMsgId = 0L,
                telegramLastAuthError = "",
                topicGroundFloorId = 0L,
                topicMainFloorId = 0L
            )
        }
    }
}
