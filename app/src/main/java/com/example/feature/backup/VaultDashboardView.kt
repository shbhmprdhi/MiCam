package com.example.feature.backup

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Logout
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SdStorage
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.protocol.CameraDeviceState
import com.example.core.telegram.ActiveBackupProgress
import com.example.core.telegram.RecentVaultActivity
import com.example.core.telegram.TelegramHealthSnapshot
import com.example.core.telegram.TelegramPayloadBuilder
import com.example.core.telegram.TelegramSmokeTestReport
import com.example.core.telegram.VaultState
import com.example.ui.components.HairlineCard
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily
import com.example.ui.theme.WarmBlueAccent
import java.util.Locale

@Composable
fun VaultDashboardView(
    health: TelegramHealthSnapshot,
    activeBackup: ActiveBackupProgress,
    recentActivity: List<RecentVaultActivity>,
    smokeTestReport: TelegramSmokeTestReport?,
    cameras: List<CameraDeviceState>,
    chatIdRaw: String,
    autoSyncTelegram: Boolean,
    syncWindow: com.example.core.data.datastore.SyncWindow = com.example.core.data.datastore.SyncWindow.LAST_24H,
    onStartBackupNow: () -> Unit,
    onPauseBackup: () -> Unit,
    onResumeBackup: () -> Unit,
    onCancelBackup: () -> Unit,
    onClearStagingCache: () -> Unit,
    onRunSmokeTest: () -> Unit,
    onUpdateSettings: (protectContent: Boolean?, stagingCapMb: Int?, autoSync: Boolean?, syncWindow: com.example.core.data.datastore.SyncWindow?) -> Unit,
    onLogoutDisconnect: (clearLocalBackupStatus: Boolean) -> Unit
) {
    val colors = MiCamThemeTokens.colors
    val context = LocalContext.current

    var menuExpanded by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var showLogoutDialog by remember { mutableStateOf(false) }
    var clearLocalStatusChecked by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Connected Bot Pill + Overflow Menu
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.surface)
                    .border(1.dp, colors.hairline, RoundedCornerShape(999.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (health.vaultState == VaultState.AUTH_ERROR) colors.crimson else colors.emerald)
                )
                Text(
                    text = "@${health.botUsername.ifBlank { "bot" }} · ${if (health.vaultState == VaultState.AUTH_ERROR) "Auth Error" else "Connected"}",
                    color = colors.textPrimary,
                    fontFamily = MonoFontFamily,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.testTag("tg_vault_overflow_btn")
                ) {
                    Icon(Icons.Rounded.MoreVert, contentDescription = "Vault menu", tint = colors.textPrimary)
                }
                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                    DropdownMenuItem(
                        text = { Text("Vault Settings") },
                        leadingIcon = { Icon(Icons.Rounded.Settings, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            showSettingsDialog = true
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Run Smoke Test") },
                        leadingIcon = { Icon(Icons.Rounded.Science, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onRunSmokeTest()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Logout / Disconnect", color = colors.crimson) },
                        leadingIcon = { Icon(Icons.Rounded.Logout, contentDescription = null, tint = colors.crimson) },
                        onClick = {
                            menuExpanded = false
                            showLogoutDialog = true
                        }
                    )
                }
            }
        }

        // Inline Red Recovery Banner on AUTH_ERROR
        AnimatedVisibility(visible = health.vaultState == VaultState.AUTH_ERROR) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.crimson.copy(alpha = 0.12f))
                    .border(1.dp, colors.crimson.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = colors.crimson)
                Column(modifier = Modifier.weight(1f)) {
                    Text("Bot Authentication Error", color = colors.crimson, fontFamily = SansFontFamily, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Text(health.lastError ?: "Bot token revoked or removed from group.", color = colors.textSecondary, fontFamily = MonoFontFamily, fontSize = 10.sp)
                }
                TextButton(onClick = { showLogoutDialog = true }) {
                    Text("Reconnect", color = colors.crimson, fontWeight = FontWeight.Bold)
                }
            }
        }

        // Hero Active Backup Card
        HairlineCard(shapeRadiusDp = 20, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(
                            imageVector = if (activeBackup.isActive) Icons.Rounded.CloudUpload else Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = if (activeBackup.isActive) WarmBlueAccent else colors.emerald,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = if (activeBackup.isActive) "${activeBackup.cameraName} • ${activeBackup.stage}" else if (health.queueCount > 0) "${health.queueCount} clips queued" else "All caught up",
                            color = colors.textPrimary,
                            fontFamily = SansFontFamily,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    if (activeBackup.speedMbps > 0f) {
                        Text(
                            text = "${"%.2f".format(Locale.US, activeBackup.speedMbps)} MB/s",
                            style = TextStyle(fontFamily = MonoFontFamily, fontSize = 11.sp, fontFeatureSettings = "tnum"),
                            color = WarmBlueAccent
                        )
                    }
                }

                if (activeBackup.isActive) {
                    val progress = if (activeBackup.totalBytes > 0L) {
                        (activeBackup.bytesTransferred.toFloat() / activeBackup.totalBytes.toFloat()).coerceIn(0f, 1f)
                    } else 0.35f
                    LinearProgressIndicator(
                        progress = { progress },
                        color = WarmBlueAccent,
                        trackColor = colors.hairline,
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(999.dp))
                    )
                    Text(
                        text = "${activeBackup.clipLabel} • Queue left: ${activeBackup.queueRemaining} • Done: ${activeBackup.completedThisSession}",
                        style = TextStyle(fontFamily = MonoFontFamily, fontSize = 10.sp, fontFeatureSettings = "tnum"),
                        color = colors.textSecondary
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { if (activeBackup.isPaused) onResumeBackup() else onPauseBackup() },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f).height(48.dp).testTag("tg_backup_pause_btn")
                        ) {
                            Icon(if (activeBackup.isPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (activeBackup.isPaused) "Resume" else "Pause", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = onCancelBackup,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f).height(48.dp).testTag("tg_backup_cancel_btn")
                        ) {
                            Icon(Icons.Rounded.Cancel, contentDescription = null, tint = colors.crimson, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Cancel", color = colors.crimson, fontSize = 12.sp)
                        }
                    }
                } else {
                    Text(
                        text = if (activeBackup.isPaused && activeBackup.stage.isNotBlank()) {
                            "${activeBackup.stage} • Latest: ${health.lastBackupLabel}"
                        } else {
                            "Latest: ${health.lastBackupLabel} • Android 16 UIDT transfer ready"
                        },
                        color = if (activeBackup.isPaused && activeBackup.stage.contains("unreachable", ignoreCase = true)) {
                            colors.crimson
                        } else {
                            colors.textSecondary
                        },
                        fontFamily = MonoFontFamily,
                        fontSize = 10.sp
                    )
                    // Sync Window selector (Last 24h default | Last 7d | All SD)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        com.example.core.data.datastore.SyncWindow.entries.forEach { window ->
                            val selected = syncWindow == window
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable {
                                        onUpdateSettings(null, null, null, window)
                                    }
                                    .testTag("tg_sync_window_${window.name.lowercase()}"),
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(34.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (selected) colors.accentPrimary else colors.surfaceSubtle)
                                        .border(
                                            1.dp,
                                            if (selected) colors.accentPrimary else colors.hairline,
                                            RoundedCornerShape(10.dp)
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = window.label,
                                        color = if (selected) colors.onAccentPrimary else colors.textSecondary,
                                        fontFamily = SansFontFamily,
                                        fontSize = 11.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                    Button(
                        onClick = onStartBackupNow,
                        enabled = health.vaultState == VaultState.CONNECTED,
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accentPrimary, contentColor = colors.onAccentPrimary),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().height(48.dp).testTag("tg_backup_now_btn")
                    ) {
                        Icon(Icons.Rounded.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Back Up Now", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        // Bot Health Panel (tabular-mono tiles + Clear Cache chip)
        HairlineCard(shapeRadiusDp = 20, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Bot Health & Pacing", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Text(
                        text = if (health.lastPingMs > 0) "${health.lastPingMs} ms • HTTP ${health.lastResponseCode}" else "Idle",
                        style = TextStyle(fontFamily = MonoFontFamily, fontSize = 10.sp, fontFeatureSettings = "tnum"),
                        color = colors.emerald
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HealthTile("Sent / Recv", "${health.requestsSent} / ${health.responsesReceived}", Modifier.weight(1f))
                    HealthTile("Pace (1m)", "${health.msgsInLastMinute}/20", Modifier.weight(1f))
                    HealthTile("Queue", "${health.queueCount}", Modifier.weight(1f))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Staging: ${"%.1f".format(Locale.US, health.stagingUsedMb)} / ${health.stagingCapMb} MB • Chat ${health.maskedChatId}",
                        style = TextStyle(fontFamily = MonoFontFamily, fontSize = 10.sp, fontFeatureSettings = "tnum"),
                        color = colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = onClearStagingCache,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.height(48.dp).testTag("tg_clear_cache_btn")
                    ) {
                        Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Clear Cache", fontSize = 11.sp)
                    }
                }
            }
        }

        // Smoke Test Result Card (when run)
        if (smokeTestReport != null) {
            HairlineCard(shapeRadiusDp = 18, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Smoke Test: ${smokeTestReport.summary}",
                        color = if (smokeTestReport.passed) colors.emerald else colors.crimson,
                        fontFamily = SansFontFamily,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                    smokeTestReport.details.forEach { d ->
                        Text("• $d", color = colors.textSecondary, fontFamily = MonoFontFamily, fontSize = 10.sp)
                    }
                }
            }
        }

        // Vault Topic Deep-Links
        HairlineCard(shapeRadiusDp = 20, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Private Vault Topics", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                if (chatIdRaw.isNotBlank()) {
                    TopicLinkRow("# General (Pinned Status)", TelegramPayloadBuilder.buildTopicDeepLink(chatIdRaw, health.topicGeneralId)) { url ->
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    }
                    if (health.topicGroundFloorId > 1L) {
                        TopicLinkRow("Ground Floor Archive", TelegramPayloadBuilder.buildTopicDeepLink(chatIdRaw, health.topicGroundFloorId)) { url ->
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                        }
                    }
                    if (health.topicMainFloorId > 1L) {
                        TopicLinkRow("Main Floor Archive", TelegramPayloadBuilder.buildTopicDeepLink(chatIdRaw, health.topicMainFloorId)) { url ->
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                        }
                    }
                }
            }
        }

        // Read-Only MicroSD Health Card (SIID 4)
        HairlineCard(shapeRadiusDp = 20, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.SdStorage, contentDescription = null, tint = colors.textPrimary, modifier = Modifier.size(18.dp))
                    Text("Camera microSD (Read-Only SIID 4)", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }
                cameras.forEach { cam ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(cam.displayName, color = colors.textSecondary, fontFamily = SansFontFamily, fontSize = 12.sp)
                        Text(
                            text = if (cam.sdTotalGb > 0f) "${"%.1f".format(Locale.US, cam.sdUsedGb)}/${"%.0f".format(Locale.US, cam.sdTotalGb)} GB (${cam.sdHealthLabel})" else "Standby",
                            style = TextStyle(fontFamily = MonoFontFamily, fontSize = 11.sp, fontFeatureSettings = "tnum"),
                            color = colors.textPrimary
                        )
                    }
                }
            }
        }

        // Recent Vault Activity (last 5 uploads)
        HairlineCard(shapeRadiusDp = 20, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Recent Uploads", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                if (recentActivity.isEmpty()) {
                    Text("No uploaded clips yet. Tap Back Up Now to archive.", color = colors.textTertiary, fontFamily = SansFontFamily, fontSize = 12.sp)
                } else {
                    recentActivity.forEach { item ->
                        androidx.compose.runtime.key(item.id) {
                            val onOpenItem = remember(item.deepLink, context) {
                                {
                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.deepLink))) }
                                    Unit
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable(onClick = onOpenItem)
                                    .padding(horizontal = 6.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("${item.cameraName} • ${item.label}", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                    Text("msg #${item.messageId} • ${"%.1f".format(Locale.US, item.sizeMb)} MB", style = TextStyle(fontFamily = MonoFontFamily, fontSize = 10.sp, fontFeatureSettings = "tnum"), color = colors.textSecondary)
                                }
                                Icon(Icons.Rounded.OpenInNew, contentDescription = "Open in Telegram", tint = WarmBlueAccent, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSettingsDialog) {
        var protect by remember { mutableStateOf(health.protectContent) }
        var capMb by remember { mutableFloatStateOf(health.stagingCapMb.toFloat()) }
        var autoSync by remember { mutableStateOf(autoSyncTelegram) }
        AlertDialog(
            onDismissRequest = { showSettingsDialog = false },
            title = { Text("Vault Settings") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Protect Content", fontSize = 13.sp)
                        Switch(
                            checked = protect,
                            onCheckedChange = { protect = it },
                            colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = colors.emerald)
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Auto-sync clips", fontSize = 13.sp)
                        Switch(checked = autoSync, onCheckedChange = { autoSync = it })
                    }
                    Column {
                        Text("Staging Cap: ${capMb.toInt()} MB (max 1024 MB)", fontFamily = MonoFontFamily, fontSize = 11.sp)
                        Slider(value = capMb, onValueChange = { capMb = it }, valueRange = 128f..1024f)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onUpdateSettings(protect, capMb.toInt(), autoSync, null)
                    showSettingsDialog = false
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showSettingsDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showLogoutDialog) {
        AlertDialog(
            onDismissRequest = { showLogoutDialog = false },
            title = { Text("Disconnect Telegram Bot?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "This wipes the encrypted Bot Token from this device and cancels any active UIDT upload job. For full security, run /revoke in @BotFather afterwards.",
                        fontSize = 12.sp
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable { clearLocalStatusChecked = !clearLocalStatusChecked }
                    ) {
                        Checkbox(checked = clearLocalStatusChecked, onCheckedChange = { clearLocalStatusChecked = it })
                        Text("Also clear local backup status badges", fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onLogoutDisconnect(clearLocalStatusChecked)
                        showLogoutDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = colors.crimson, contentColor = Color.White),
                    modifier = Modifier.testTag("tg_confirm_logout_btn")
                ) { Text("Disconnect") }
            },
            dismissButton = {
                TextButton(onClick = { showLogoutDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun HealthTile(label: String, value: String, modifier: Modifier = Modifier) {
    val colors = MiCamThemeTokens.colors
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(colors.canvas)
            .border(1.dp, colors.hairline, RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(label, color = colors.textTertiary, fontFamily = SansFontFamily, fontSize = 10.sp)
        Text(
            text = value,
            color = colors.textPrimary,
            style = TextStyle(fontFamily = MonoFontFamily, fontSize = 13.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"),
            maxLines = 1
        )
    }
}

@Composable
private fun TopicLinkRow(title: String, url: String, onOpen: (String) -> Unit) {
    val colors = MiCamThemeTokens.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.canvas)
            .border(1.dp, colors.hairline, RoundedCornerShape(12.dp))
            .clickable { onOpen(url) }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        Icon(Icons.Rounded.OpenInNew, contentDescription = "Open $title", tint = WarmBlueAccent, modifier = Modifier.size(16.dp))
    }
}
