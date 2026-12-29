package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.data.datastore.MiCamPreferences
import com.example.core.protocol.CameraDeviceState
import com.example.core.telegram.ActiveBackupProgress
import com.example.core.telegram.BotIdentity
import com.example.core.telegram.ChatSecurityAudit
import com.example.core.telegram.DetectedGroupCandidate
import com.example.core.telegram.RecentVaultActivity
import com.example.core.telegram.TelegramHealthSnapshot
import com.example.core.telegram.TelegramSmokeTestReport
import com.example.core.telegram.VaultRecoveryManifest
import com.example.core.telegram.VaultState
import com.example.feature.backup.TelegramSetupWizard
import com.example.feature.backup.VaultDashboardView
import com.example.ui.components.ProfileAvatarButton
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily

/**
 * Backup / Private Telegram Vault screen gated strictly by [VaultState]:
 * - `NOT_CONFIGURED` -> 4-step interactive [TelegramSetupWizard]
 * - `CONNECTED` / `AUTH_ERROR` -> [VaultDashboardView] (wizard completely hidden)
 */
@Composable
fun BackupScreen(
    prefs: MiCamPreferences,
    cameras: List<CameraDeviceState>,
    vaultState: VaultState,
    health: TelegramHealthSnapshot,
    activeBackup: ActiveBackupProgress,
    recentActivity: List<RecentVaultActivity>,
    smokeTestReport: TelegramSmokeTestReport?,
    onVerifyBotToken: suspend (String) -> Result<Pair<BotIdentity, Long>>,
    onAutoDetectGroups: suspend (String) -> Result<List<DetectedGroupCandidate>>,
    onAuditGroup: suspend (String, String, Long) -> Result<ChatSecurityAudit>,
    onAutoCreateTopics: suspend (String, String, Long, Long) -> Result<Pair<Long, Long>>,
    onRecoverManifest: (String?) -> VaultRecoveryManifest?,
    onCompleteSetup: suspend (
        token: String,
        identity: BotIdentity,
        chatId: String,
        groundTopicId: Long,
        mainTopicId: Long,
        protectContent: Boolean,
        stagingCapMb: Int
    ) -> Result<Long>,
    onStartBackupNow: () -> Unit,
    onPauseBackup: () -> Unit,
    onResumeBackup: () -> Unit,
    onCancelBackup: () -> Unit,
    onClearStagingCache: () -> Unit,
    onRunSmokeTest: () -> Unit,
    onUpdateSettings: (protectContent: Boolean?, stagingCapMb: Int?, autoSync: Boolean?, syncWindow: com.example.core.data.datastore.SyncWindow?) -> Unit,
    onLogoutDisconnect: (clearLocalBackupStatus: Boolean) -> Unit,
    onOpenSettings: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .widthIn(max = 600.dp),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 12.dp,
                bottom = 112.dp + navBarBottom
            ),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "Private Vault",
                            color = colors.textPrimary,
                            fontFamily = SansFontFamily,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (vaultState == VaultState.NOT_CONFIGURED) {
                                "Bot API HTTPS Setup • Hardware-Encrypted"
                            } else {
                                "Private Telegram Forum Archive • Protect ${if (health.protectContent) "ON" else "OFF"}"
                            },
                            color = colors.textSecondary,
                            fontFamily = MonoFontFamily,
                            fontSize = 10.sp
                        )
                    }
                    ProfileAvatarButton(onClick = onOpenSettings)
                }
            }

            item {
                if (vaultState == VaultState.NOT_CONFIGURED) {
                    TelegramSetupWizard(
                        onVerifyBotToken = onVerifyBotToken,
                        onAutoDetectGroups = onAutoDetectGroups,
                        onAuditGroup = onAuditGroup,
                        onAutoCreateTopics = onAutoCreateTopics,
                        onRecoverManifest = onRecoverManifest,
                        onCompleteSetup = onCompleteSetup
                    )
                } else {
                    VaultDashboardView(
                        health = health,
                        activeBackup = activeBackup,
                        recentActivity = recentActivity,
                        smokeTestReport = smokeTestReport,
                        cameras = cameras,
                        chatIdRaw = prefs.telegramChatId,
                        autoSyncTelegram = prefs.autoSyncTelegram,
                        syncWindow = prefs.telegramSyncWindow,
                        onStartBackupNow = onStartBackupNow,
                        onPauseBackup = onPauseBackup,
                        onResumeBackup = onResumeBackup,
                        onCancelBackup = onCancelBackup,
                        onClearStagingCache = onClearStagingCache,
                        onRunSmokeTest = onRunSmokeTest,
                        onUpdateSettings = onUpdateSettings,
                        onLogoutDisconnect = onLogoutDisconnect
                    )
                }
            }
        }
    }
}
