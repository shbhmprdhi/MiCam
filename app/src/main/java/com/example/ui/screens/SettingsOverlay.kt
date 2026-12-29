package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.ManageAccounts
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.example.core.updater.UpdateChannel
import com.example.core.updater.UpdateUiState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.core.data.datastore.DecoderMode
import com.example.core.data.datastore.MediaTierMode
import com.example.core.data.datastore.MiCamPreferences
import com.example.core.data.datastore.UploadOrder
import com.example.core.network.NetworkStatus
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.ConnectionState
import com.example.ui.ManualCloudRefreshState
import com.example.ui.components.HairlineCard
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily
import com.example.ui.theme.WarmBlueAccent

@Composable
fun SettingsOverlay(
    visible: Boolean,
    prefs: MiCamPreferences,
    cameras: List<CameraDeviceState>,
    networkStatus: NetworkStatus,
    isHardwareEncrypted: Boolean,
    cloudRefreshState: ManualCloudRefreshState = ManualCloudRefreshState(),
    isDiscoveringLan: Boolean = false,
    lanDiscoveryResult: com.example.core.protocol.DiscoveryResult? = null,
    onDiscoverLan: () -> Unit = {},
    onRefreshCamerasFromCloud: () -> Unit = {},
    onClose: () -> Unit,
    onSetDarkTheme: (Boolean) -> Unit,
    onSetAutoPip: (Boolean) -> Unit,
    onSetRetentionMonths: (Int) -> Unit,
    onSetUploadOrder: (UploadOrder) -> Unit,
    onSetRdt5Thumb: (Boolean) -> Unit,
    onSetStagingCapMb: (Int) -> Unit,
    onSetMediaTier: (MediaTierMode) -> Unit,
    onSetDecoderMode: (DecoderMode) -> Unit = {},
    updateState: UpdateUiState = UpdateUiState.Idle,
    onUpdateRepoSlug: (String) -> Unit = {},
    onUpdateChannel: (UpdateChannel) -> Unit = {},
    onUpdateAutoCheck: (Boolean) -> Unit = {},
    onUpdatePat: (String) -> Unit = {},
    onCheckForUpdates: () -> Unit = {},
    onResetSkippedUpdates: () -> Unit = {},
    onSignOut: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    var expandedSection by remember { mutableStateOf<String?>(null) }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180)) + slideInVertically(tween(220, easing = FastOutSlowInEasing)) { it / 14 },
        exit = fadeOut(tween(140)) + slideOutVertically(tween(180, easing = FastOutSlowInEasing)) { it / 14 }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = if (colors.isDark) 0.72f else 0.45f))
                .clickable(onClick = onClose)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 12.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center
        ) {
            HairlineCard(
                shapeRadiusDp = 28,
                backgroundColor = colors.surface,
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 520.dp)
                    .clickable(enabled = false) {}
                    .testTag("settings_dynamic_window")
            ) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.settings_title),
                        color = colors.textPrimary,
                        fontFamily = SansFontFamily,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold
                    )
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier.testTag("settings_close_button")
                    ) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(colors.surfaceSubtle),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.cd_close),
                                tint = colors.textPrimary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // Profile Header Card
                    HairlineCard(
                        shapeRadiusDp = 18,
                        backgroundColor = colors.surfaceSubtle
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Image(
                                painter = painterResource(id = R.drawable.img_profile_avatar),
                                contentDescription = "User profile avatar",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(50.dp)
                                    .clip(CircleShape)
                                    .border(1.5.dp, colors.hairlineStrong, CircleShape)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = prefs.profileName,
                                    color = colors.textPrimary,
                                    fontFamily = SansFontFamily,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                val accountSubtitle = when {
                                    prefs.xiaomiEmail.isNotBlank() -> prefs.xiaomiEmail
                                    prefs.xiaomiUserId.isNotBlank() && prefs.xiaomiAuthToken.isNotBlank() ->
                                        "Signed in • ID ${prefs.xiaomiUserId} (${prefs.xiaomiRegion.ifBlank { "i2" }})"
                                    prefs.xiaomiUserId.isNotBlank() ->
                                        "ID ${prefs.xiaomiUserId} • Session expired"
                                    else -> "Not signed in"
                                }
                                Text(
                                    text = accountSubtitle,
                                    color = colors.textSecondary,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 11.sp
                                )
                                Spacer(Modifier.height(4.dp))
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(Icons.Rounded.Lock, null, tint = colors.emerald, modifier = Modifier.size(12.dp))
                                    Text(
                                        text = if (isHardwareEncrypted) "Tink Keystore Encrypted" else "Proto DataStore Active",
                                        color = colors.emerald,
                                        fontFamily = MonoFontFamily,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }
                    }

                    // 3 Live Status Pills (GroundFloor, MainFloor, WLAN / SoftAP + Upstream)
                    val gf = cameras.firstOrNull { it.id == "groundfloor" }
                    val mf = cameras.firstOrNull { it.id == "mainfloor" }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StatusMiniCard(
                            title = "GroundFloor",
                            status = gf?.connectionState?.name?.lowercase()?.replaceFirstChar { it.uppercase() } ?: "Offline",
                            dotColor = statusColor(gf?.connectionState),
                            modifier = Modifier.weight(1f)
                        )
                        StatusMiniCard(
                            title = "MainFloor",
                            status = mf?.connectionState?.name?.lowercase()?.replaceFirstChar { it.uppercase() } ?: "Offline",
                            dotColor = statusColor(mf?.connectionState),
                            modifier = Modifier.weight(1f)
                        )
                        StatusMiniCard(
                            title = networkStatus.softApInterface,
                            status = if (networkStatus.upstreamValidated) "Online" else "LAN Only",
                            dotColor = if (networkStatus.upstreamValidated) colors.emerald else colors.amber,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    // Dark Theme Switch Card
                    HairlineCard(shapeRadiusDp = 18) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = if (prefs.darkTheme) Icons.Rounded.DarkMode else Icons.Rounded.LightMode,
                                    contentDescription = null,
                                    tint = colors.textPrimary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Column {
                                    Text(
                                        text = if (prefs.darkTheme) "AMOLED Dark Theme" else "Warm Ivory Theme",
                                        color = colors.textPrimary,
                                        fontFamily = SansFontFamily,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        text = "1dp hairlines • Mi 11 Lite NE 5G",
                                        color = colors.textTertiary,
                                        fontFamily = MonoFontFamily,
                                        fontSize = 9.sp
                                    )
                                }
                            }
                            Switch(
                                checked = prefs.darkTheme,
                                onCheckedChange = onSetDarkTheme,
                                modifier = Modifier.testTag("settings_dark_theme_switch"),
                                colors = SwitchDefaults.colors(
                                    checkedTrackColor = colors.accentPrimary,
                                    checkedThumbColor = colors.onAccentPrimary,
                                    uncheckedTrackColor = colors.surfaceSubtle,
                                    uncheckedBorderColor = colors.hairlineStrong
                                )
                            )
                        }
                    }

                    // Menu Rows (Account, Camera Info, WLAN/PiP/Backup Preferences, About)
                    HairlineCard(shapeRadiusDp = 18) {
                        SettingsActionRow(
                            icon = Icons.Rounded.ManageAccounts,
                            title = "Account Management",
                            subtitle = "Xiaomi India (i2) • Telegram ${prefs.telegramChatId}",
                            onClick = { expandedSection = if (expandedSection == "account") null else "account" }
                        )
                        AnimatedVisibility(
                            visible = expandedSection == "account",
                            enter = expandVertically(tween(180)) + fadeIn(tween(140)),
                            exit = shrinkVertically(tween(140)) + fadeOut(tween(100))
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(colors.surfaceSubtle)
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                val region = prefs.xiaomiRegion.ifBlank { "i2" }
                                val refreshStatus = if (prefs.xiaomiPassToken.isNotBlank()) "passToken ready (auto-refresh)" else "sign in again to enable refresh"
                                Text("Discovery: $region.api.io.mi.com/app/v2/home/device_list_page", color = colors.textSecondary, fontFamily = MonoFontFamily, fontSize = 10.sp)
                                Text("Tickets: $region.api.io.mi.com/app/v2/device/miss_get_vendor", color = colors.textSecondary, fontFamily = MonoFontFamily, fontSize = 10.sp)
                                Text("Session: $refreshStatus", color = colors.textSecondary, fontFamily = MonoFontFamily, fontSize = 10.sp)
                                Text("Forum Topics: # General · Ground Floor · MainFloor", color = colors.textSecondary, fontFamily = MonoFontFamily, fontSize = 10.sp)
                            }
                        }

                        HorizontalDivider(color = colors.hairline)

                        SettingsActionRow(
                            icon = Icons.Rounded.Videocam,
                            title = "Camera & Device Info",
                            subtitle = "2× MJSXJ18CM (chuangmi.camera.029b06)",
                            onClick = { expandedSection = if (expandedSection == "cameras") null else "cameras" }
                        )
                        AnimatedVisibility(
                            visible = expandedSection == "cameras",
                            enter = expandVertically(tween(180)) + fadeIn(tween(140)),
                            exit = shrinkVertically(tween(140)) + fadeOut(tween(100))
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(colors.surfaceSubtle)
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                cameras.forEach { cam ->
                                    Text(
                                        "${cam.displayName}: ${cam.lanIp} • FW ${cam.firmware} • MISS ${cam.missVersion}",
                                        color = colors.textSecondary,
                                        fontFamily = MonoFontFamily,
                                        fontSize = 10.sp
                                    )
                                }
                                Spacer(Modifier.height(6.dp))
                                val canRefresh = !cloudRefreshState.isRefreshing && cloudRefreshState.cooldownSec <= 0
                                OutlinedButton(
                                    onClick = onRefreshCamerasFromCloud,
                                    enabled = canRefresh,
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        contentColor = colors.textPrimary
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("settings_refresh_cloud_cameras_btn")
                                ) {
                                    if (cloudRefreshState.isRefreshing) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                            color = colors.accentPrimary
                                        )
                                        Spacer(Modifier.size(8.dp))
                                        Text(
                                            text = "Refreshing from Xiaomi Cloud…",
                                            fontFamily = SansFontFamily,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Rounded.Refresh,
                                            contentDescription = "Refresh cameras from Xiaomi Cloud",
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(Modifier.size(8.dp))
                                        Text(
                                            text = if (cloudRefreshState.cooldownSec > 0) {
                                                "Refresh Cameras from Xiaomi Cloud (${cloudRefreshState.cooldownSec}s)"
                                            } else {
                                                "Refresh Cameras from Xiaomi Cloud"
                                            },
                                            fontFamily = SansFontFamily,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                    }
                                }
                                Text(
                                    text = cloudRefreshState.message
                                        ?: "Zero-cloud boot active. Manual refresh has a 60s cooldown.",
                                    color = colors.textTertiary,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 9.sp
                                )
                            }
                        }

                        HorizontalDivider(color = colors.hairline)

                        SettingsActionRow(
                            icon = Icons.Rounded.Wifi,
                            title = "WLAN, PiP & Backup Preferences",
                            subtitle = "Auto-PiP • ${prefs.retentionMonths}mo • ${prefs.stagingCapMb} MB cap",
                            onClick = { expandedSection = if (expandedSection == "prefs") null else "prefs" }
                        )
                        AnimatedVisibility(
                            visible = expandedSection == "prefs",
                            enter = expandVertically(tween(180)) + fadeIn(tween(140)),
                            exit = shrinkVertically(tween(140)) + fadeOut(tween(100))
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(colors.surfaceSubtle)
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    "SoftAP: ${networkStatus.softApInterface} (${networkStatus.softApSubnet}) • Upstream: ${networkStatus.upstreamLabel}",
                                    color = colors.textSecondary,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 10.sp
                                )
                                PrefSwitchLine("Auto-PiP on Home exit", prefs.autoPipOnHome, onSetAutoPip)
                                PrefSwitchLine("Optional RDT 5 Thumbnail", prefs.rdt5ThumbEnabled, onSetRdt5Thumb)

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Retention", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 12.sp)
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        SegmentedChip("3 mo", prefs.retentionMonths == 3, { onSetRetentionMonths(3) })
                                        SegmentedChip("6 mo", prefs.retentionMonths == 6, { onSetRetentionMonths(6) })
                                    }
                                }

                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("Upload Order", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 12.sp)
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        UploadOrder.entries.forEach { order ->
                                            SegmentedChip(
                                                label = order.label.substringBefore(" "),
                                                selected = prefs.uploadOrder == order,
                                                onClick = { onSetUploadOrder(order) }
                                            )
                                        }
                                    }
                                }

                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        "Staging Cap: ${prefs.stagingCapMb} MB (512–1024 MB)",
                                        color = colors.textPrimary,
                                        fontFamily = MonoFontFamily,
                                        fontSize = 11.sp
                                    )
                                    Slider(
                                        value = prefs.stagingCapMb.toFloat(),
                                        onValueChange = { onSetStagingCapMb(((it / 64f).toInt() * 64).coerceIn(512, 1024)) },
                                        valueRange = 512f..1024f,
                                        colors = SliderDefaults.colors(
                                            thumbColor = colors.accentPrimary,
                                            activeTrackColor = colors.accentPrimary
                                        )
                                    )
                                }

                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("Media Tier Mode", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 12.sp)
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        MediaTierMode.entries.forEach { tier ->
                                            SegmentedChip(
                                                label = "Tier ${tier.tier}",
                                                selected = prefs.mediaTierMode == tier,
                                                onClick = { onSetMediaTier(tier) }
                                            )
                                        }
                                    }
                                }

                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("HEVC Decoder Mode", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 12.sp)
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        DecoderMode.entries.forEach { mode ->
                                            SegmentedChip(
                                                label = mode.label,
                                                selected = prefs.decoderMode == mode,
                                                onClick = { onSetDecoderMode(mode) },
                                                modifier = Modifier.testTag(
                                                    if (mode == DecoderMode.AUTO_HW_TO_SW) "settings_decoder_auto" else "settings_decoder_sw"
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = colors.hairline)

                        // Dual-Channel In-App Updater (Public-Repo Friendly, No PAT Required)
                        val activeChannel = UpdateChannel.fromStored(prefs.updaterChannel)
                        SettingsActionRow(
                            icon = Icons.Rounded.SystemUpdate,
                            title = "Updates",
                            subtitle = "${activeChannel.label} channel • v${com.example.BuildConfig.VERSION_NAME} • No PAT needed",
                            onClick = { expandedSection = if (expandedSection == "updates") null else "updates" }
                        )
                        AnimatedVisibility(
                            visible = expandedSection == "updates",
                            enter = expandVertically(tween(180)) + fadeIn(tween(140)),
                            exit = shrinkVertically(tween(140)) + fadeOut(tween(100))
                        ) {
                            var repoDraft by remember(prefs.updaterRepoSlug) { mutableStateOf(prefs.updaterRepoSlug) }
                            var showPatField by remember { mutableStateOf(false) }
                            var patDraft by remember(prefs.updaterPat) { mutableStateOf(prefs.updaterPat) }

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(colors.surfaceSubtle)
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedTextField(
                                    value = repoDraft,
                                    onValueChange = {
                                        repoDraft = it
                                        onUpdateRepoSlug(it)
                                    },
                                    label = { Text("GitHub Repo (owner/repo)", fontSize = 11.sp) },
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("settings_updater_repo_input")
                                )
                                Text(
                                    text = "Public repos require no PAT. Stable uses direct update-stable.json; Beta caches releases with ETag.",
                                    color = colors.textSecondary,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 10.sp,
                                    lineHeight = 14.sp
                                )

                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("Release Channel", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 12.sp)
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        UpdateChannel.entries.forEach { ch ->
                                            SegmentedChip(
                                                label = ch.label,
                                                selected = activeChannel == ch,
                                                onClick = { onUpdateChannel(ch) },
                                                modifier = Modifier.testTag("settings_updater_channel_${ch.apiValue}")
                                            )
                                        }
                                    }
                                    if (activeChannel == UpdateChannel.STABLE &&
                                        com.example.BuildConfig.VERSION_NAME.contains("-beta", ignoreCase = true)
                                    ) {
                                        Text(
                                            text = "On newer Beta — you'll move to Stable on the next Stable release",
                                            color = colors.amber,
                                            fontFamily = MonoFontFamily,
                                            fontSize = 10.sp
                                        )
                                    }
                                }

                                PrefSwitchLine(
                                    label = if (activeChannel == UpdateChannel.BETA) "Auto-check every 3h" else "Auto-check every 12h",
                                    checked = prefs.updaterAutoCheck,
                                    onChange = onUpdateAutoCheck
                                )

                                val statusText = when (updateState) {
                                    UpdateUiState.Idle -> "Ready to check"
                                    UpdateUiState.Checking -> "Checking GitHub Releases..."
                                    is UpdateUiState.UpToDate -> updateState.message
                                    is UpdateUiState.DowngradeBlocked -> updateState.message
                                    is UpdateUiState.Available -> "Update available: v${updateState.candidate.versionName}"
                                    is UpdateUiState.Downloading -> "Downloading v${updateState.candidate.versionName}..."
                                    is UpdateUiState.ReadyToInstall -> "Verified APK ready to install"
                                    is UpdateUiState.NeedsInstallPermission -> "Grant unknown-app install permission"
                                    is UpdateUiState.Error -> updateState.message
                                }
                                Text(
                                    text = statusText,
                                    color = if (updateState is UpdateUiState.Error) colors.crimson else colors.textSecondary,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 10.sp
                                )

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Button(
                                        onClick = {
                                            onUpdateRepoSlug(repoDraft)
                                            onCheckForUpdates()
                                        },
                                        enabled = updateState !is UpdateUiState.Checking,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = colors.accentPrimary,
                                            contentColor = colors.onAccentPrimary
                                        ),
                                        modifier = Modifier.testTag("settings_updater_check_button")
                                    ) {
                                        if (updateState is UpdateUiState.Checking) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(14.dp),
                                                strokeWidth = 2.dp,
                                                color = colors.onAccentPrimary
                                            )
                                        } else {
                                            Text("Check Now", fontFamily = SansFontFamily, fontSize = 12.sp)
                                        }
                                    }
                                    OutlinedButton(
                                        onClick = onResetSkippedUpdates,
                                        modifier = Modifier.testTag("settings_updater_reset_skipped")
                                    ) {
                                        Text("Reset skipped", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 11.sp)
                                    }
                                }

                                TextButton(
                                    onClick = { showPatField = !showPatField },
                                    modifier = Modifier.testTag("settings_updater_pat_toggle")
                                ) {
                                    Text(
                                        text = if (showPatField) "Hide optional GitHub PAT" else "Optional: Add GitHub PAT (Tink-encrypted)",
                                        color = colors.textSecondary,
                                        fontFamily = SansFontFamily,
                                        fontSize = 11.sp
                                    )
                                }
                                AnimatedVisibility(visible = showPatField) {
                                    OutlinedTextField(
                                        value = patDraft,
                                        onValueChange = {
                                            patDraft = it
                                            onUpdatePat(it)
                                        },
                                        label = { Text("GitHub PAT (optional, private repos only)", fontSize = 10.sp) },
                                        visualTransformation = PasswordVisualTransformation(),
                                        singleLine = true,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("settings_updater_pat_input")
                                    )
                                }
                            }
                        }

                        HorizontalDivider(color = colors.hairline)

                        // Post-login Troubleshooting (manual miIO UDP 54321 LAN discovery)
                        SettingsActionRow(
                            icon = Icons.Rounded.Radar,
                            title = "Troubleshooting",
                            subtitle = "Manual miIO UDP 54321 LAN scan",
                            onClick = { expandedSection = if (expandedSection == "troubleshooting") null else "troubleshooting" }
                        )
                        AnimatedVisibility(
                            visible = expandedSection == "troubleshooting",
                            enter = expandVertically(tween(180)) + fadeIn(tween(140)),
                            exit = shrinkVertically(tween(140)) + fadeOut(tween(100))
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(colors.surfaceSubtle)
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "LAN Camera Discovery",
                                            color = colors.textPrimary,
                                            fontFamily = SansFontFamily,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                        Text(
                                            text = "Ground Floor · Main Floor · UDP 54321",
                                            color = colors.textSecondary,
                                            fontFamily = MonoFontFamily,
                                            fontSize = 10.sp
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = onDiscoverLan,
                                        enabled = !isDiscoveringLan,
                                        modifier = Modifier.testTag("settings_lan_scan_button")
                                    ) {
                                        if (isDiscoveringLan) {
                                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                        } else {
                                            Icon(Icons.Rounded.Radar, null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.size(6.dp))
                                            Text("Scan", fontFamily = SansFontFamily, fontSize = 12.sp)
                                        }
                                    }
                                }
                                if (lanDiscoveryResult != null) {
                                    Text(
                                        text = lanDiscoveryResult.message,
                                        color = colors.textSecondary,
                                        fontFamily = MonoFontFamily,
                                        fontSize = 10.sp
                                    )
                                }
                            }
                        }

                        HorizontalDivider(color = colors.hairline)

                        SettingsActionRow(
                            icon = Icons.Rounded.Info,
                            title = "About MiCam",
                            subtitle = "100% Pure Kotlin • No native .so • No Go/NDK",
                            onClick = { expandedSection = if (expandedSection == "about") null else "about" }
                        )
                        AnimatedVisibility(
                            visible = expandedSection == "about",
                            enter = expandVertically(tween(180)) + fadeIn(tween(140)),
                            exit = shrinkVertically(tween(140)) + fadeOut(tween(100))
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(colors.surfaceSubtle)
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Image(
                                    painter = painterResource(id = R.drawable.ic_micam_camera),
                                    contentDescription = stringResource(R.string.cd_camera_logo),
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Color.White)
                                )
                                Text(
                                    text = "MiCam standalone client for Xiaomi MJSXJ18CM (FW 5.1.6_0500, MISS 3.2.7.0). Strictly read-only SD (SIID 4) and RDT allowlist (1, 5, 6).",
                                    color = colors.textSecondary,
                                    fontFamily = SansFontFamily,
                                    fontSize = 11.sp,
                                    lineHeight = 16.sp
                                )
                            }
                        }
                    }

                    // Sign Out Button
                    HairlineCard(shapeRadiusDp = 16) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp)
                                .clickable(onClick = onSignOut)
                                .padding(horizontal = 16.dp)
                                .testTag("settings_signout_button"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.Logout, null, tint = colors.crimson, modifier = Modifier.size(18.dp))
                            Text(
                                text = "Sign Out",
                                color = colors.crimson,
                                fontFamily = SansFontFamily,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                }
            }
        }
    }
}

@Composable
private fun statusColor(state: ConnectionState?): Color {
    val colors = MiCamThemeTokens.colors
    return when (state) {
        ConnectionState.LIVE -> colors.emerald
        ConnectionState.RECONNECTING -> colors.amber
        ConnectionState.OFFLINE, null -> colors.crimson
    }
}

@Composable
private fun StatusMiniCard(
    title: String,
    status: String,
    dotColor: Color,
    modifier: Modifier = Modifier
) {
    val colors = MiCamThemeTokens.colors
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surfaceSubtle)
            .border(1.dp, colors.hairline, RoundedCornerShape(14.dp))
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = title,
            color = colors.textTertiary,
            fontFamily = MonoFontFamily,
            fontSize = 9.sp,
            maxLines = 1
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = status,
                color = colors.textPrimary,
                fontFamily = SansFontFamily,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun SettingsActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f)
        ) {
            Icon(icon, null, tint = colors.textPrimary, modifier = Modifier.size(20.dp))
            Column {
                Text(
                    title,
                    color = colors.textPrimary,
                    fontFamily = SansFontFamily,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    subtitle,
                    color = colors.textSecondary,
                    fontFamily = MonoFontFamily,
                    fontSize = 10.sp,
                    maxLines = 1
                )
            }
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = colors.textTertiary, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun SegmentedChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MiCamThemeTokens.colors
    val shape = RoundedCornerShape(10.dp)
    val bgColor by animateColorAsState(
        targetValue = if (selected) WarmBlueAccent else colors.surface,
        animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing),
        label = "settings_chip_bg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) WarmBlueAccent else colors.hairline,
        animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing),
        label = "settings_chip_border"
    )
    val textColor by animateColorAsState(
        targetValue = if (selected) Color.White else colors.textPrimary,
        animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing),
        label = "settings_chip_fg"
    )
    Box(
        modifier = modifier
            .height(48.dp)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .height(36.dp)
                .clip(shape)
                .background(bgColor)
                .border(1.dp, borderColor, shape)
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                color = textColor,
                fontFamily = SansFontFamily,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun PrefSwitchLine(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val colors = MiCamThemeTokens.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            color = colors.textPrimary,
            fontFamily = SansFontFamily,
            fontSize = 12.sp
        )
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedTrackColor = colors.accentPrimary,
                checkedThumbColor = colors.onAccentPrimary,
                uncheckedTrackColor = colors.surfaceSubtle,
                uncheckedBorderColor = colors.hairlineStrong
            )
        )
    }
}
