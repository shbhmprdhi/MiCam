package com.example.core.updater

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily
import java.util.Locale

/**
 * Solid **opaque** Material 3 update bottom sheet (warm-ivory Light / AMOLED Dark).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdateBottomSheet(
    state: UpdateUiState,
    onDismiss: () -> Unit,
    onSkipVersion: (Long) -> Unit,
    onStartDownload: (UpdateCandidate) -> Unit,
    onInstallApk: (String) -> Unit,
    onGrantInstallPermission: () -> Unit
) {
    val showSheet = state is UpdateUiState.Available ||
        state is UpdateUiState.Downloading ||
        state is UpdateUiState.ReadyToInstall ||
        state is UpdateUiState.NeedsInstallPermission ||
        state is UpdateUiState.DowngradeBlocked ||
        state is UpdateUiState.Error

    if (!showSheet) return

    val colors = MiCamThemeTokens.colors
    // Strict opaque sheet surface matching warm-ivory Light / AMOLED Dark
    val opaqueContainer = if (colors.isDark) Color(0xFF0A0A0B) else Color(0xFFFAF8F4)
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = opaqueContainer,
        scrimColor = Color.Black.copy(alpha = if (colors.isDark) 0.72f else 0.45f),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        modifier = Modifier.testTag("update_bottom_sheet")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            when (state) {
                is UpdateUiState.Available -> {
                    val c = state.candidate
                    UpdateHeader(c = c)
                    if (c.isMeteredConnection) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(colors.amber.copy(alpha = 0.14f))
                                .border(1.dp, colors.amber.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Rounded.WarningAmber, null, tint = colors.amber, modifier = Modifier.size(16.dp))
                            Text(
                                text = "You're on mobile data.",
                                color = colors.textPrimary,
                                fontFamily = SansFontFamily,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    ChangelogCard(c.changelog)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            onClick = { onSkipVersion(c.versionCode) },
                            modifier = Modifier.testTag("update_skip_button")
                        ) {
                            Text("Don't ask again", color = colors.textSecondary, fontFamily = SansFontFamily, fontSize = 12.sp)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = onDismiss,
                                modifier = Modifier.testTag("update_later_button")
                            ) {
                                Text("Later", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 12.sp)
                            }
                            Button(
                                onClick = { onStartDownload(c) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colors.accentPrimary,
                                    contentColor = colors.onAccentPrimary
                                ),
                                modifier = Modifier.testTag("update_now_button")
                            ) {
                                Icon(Icons.Rounded.Download, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.size(6.dp))
                                Text("Update", fontFamily = SansFontFamily, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }

                is UpdateUiState.Downloading -> {
                    val c = state.candidate
                    UpdateHeader(c = c)
                    val progress = if (state.totalBytes > 0L) {
                        (state.downloadedBytes.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f)
                    } else 0f
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = colors.accentPrimary,
                        trackColor = colors.surfaceSubtle
                    )
                    val dlMb = state.downloadedBytes / (1024f * 1024f)
                    val totMb = state.totalBytes / (1024f * 1024f)
                    val spdKb = state.speedBytesPerSec / 1024f
                    Text(
                        text = String.format(Locale.US, "%.1f / %.1f MB · %.0f KB/s · Verifying SHA-256 on completion", dlMb, totMb, spdKb),
                        color = colors.textSecondary,
                        fontFamily = MonoFontFamily,
                        fontSize = 10.sp
                    )
                }

                is UpdateUiState.ReadyToInstall -> {
                    val c = state.candidate
                    UpdateHeader(c = c)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.CheckCircle, null, tint = colors.emerald, modifier = Modifier.size(18.dp))
                        Text(
                            text = "SHA-256 verified. Ready to install.",
                            color = colors.textPrimary,
                            fontFamily = SansFontFamily,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(onClick = onDismiss) {
                            Text("Close", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 12.sp)
                        }
                        Spacer(Modifier.size(8.dp))
                        Button(
                            onClick = { onInstallApk(state.apkPath) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accentPrimary,
                                contentColor = colors.onAccentPrimary
                            ),
                            modifier = Modifier.testTag("update_install_button")
                        ) {
                            Text("Install", fontFamily = SansFontFamily, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                is UpdateUiState.NeedsInstallPermission -> {
                    val c = state.candidate
                    UpdateHeader(c = c)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.Security, null, tint = colors.amber, modifier = Modifier.size(18.dp))
                        Text(
                            text = "Allow \"Install unknown apps\" for MiCam to finish updating.",
                            color = colors.textPrimary,
                            fontFamily = SansFontFamily,
                            fontSize = 13.sp
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        OutlinedButton(onClick = onDismiss) {
                            Text("Later", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 12.sp)
                        }
                        Spacer(Modifier.size(8.dp))
                        Button(
                            onClick = {
                                onGrantInstallPermission()
                                onInstallApk(state.apkPath)
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accentPrimary,
                                contentColor = colors.onAccentPrimary
                            )
                        ) {
                            Text("Open Settings", fontFamily = SansFontFamily, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                is UpdateUiState.DowngradeBlocked -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(Icons.Rounded.WarningAmber, null, tint = colors.amber, modifier = Modifier.size(22.dp))
                        Text(
                            text = state.message,
                            color = colors.textPrimary,
                            fontFamily = SansFontFamily,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Button(onClick = onDismiss) { Text("OK") }
                    }
                }

                is UpdateUiState.Error -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(Icons.Rounded.ErrorOutline, null, tint = colors.crimson, modifier = Modifier.size(22.dp))
                        Text(
                            text = state.message,
                            color = colors.textPrimary,
                            fontFamily = SansFontFamily,
                            fontSize = 13.sp
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Button(onClick = onDismiss) { Text("Dismiss") }
                    }
                }

                else -> Unit
            }
        }
    }
}

@Composable
private fun UpdateHeader(c: UpdateCandidate) {
    val colors = MiCamThemeTokens.colors
    val sizeMb = if (c.sizeBytes > 0L) String.format(Locale.US, "%.1f MB", c.sizeBytes / (1024f * 1024f)) else "APK"
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Image(
            painter = painterResource(id = R.drawable.ic_micam_camera),
            contentDescription = "MiCam app icon",
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color.White)
                .border(1.dp, colors.hairline, RoundedCornerShape(12.dp))
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "MiCam v${c.versionName} · ${c.channel.label} · $sizeMb",
                color = colors.textPrimary,
                fontFamily = SansFontFamily,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "SHA-256 verified · Build ${c.versionCode}",
                color = colors.textSecondary,
                fontFamily = MonoFontFamily,
                fontSize = 10.sp
            )
        }
    }
}

@Composable
private fun ChangelogCard(bullets: List<String>) {
    val colors = MiCamThemeTokens.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surfaceSubtle)
            .border(1.dp, colors.hairline, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = "What's new",
            color = colors.textPrimary,
            fontFamily = SansFontFamily,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold
        )
        val items = if (bullets.isNotEmpty()) bullets else listOf("Bug fixes and performance improvements.")
        items.forEach { line ->
            Text(
                text = "• $line",
                color = colors.textSecondary,
                fontFamily = SansFontFamily,
                fontSize = 12.sp,
                lineHeight = 17.sp
            )
        }
    }
}
