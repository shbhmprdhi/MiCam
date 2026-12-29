package com.example.ui.screens

import android.graphics.Bitmap
import android.view.TextureView
import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.core.media.HevcDecoderLadder
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.ConnectionState
import com.example.core.protocol.StreamQuality
import com.example.core.protocol.formatTitleCaseCameraName
import com.example.ui.components.HairlineCard
import com.example.ui.components.LiveCameraSurface
import com.example.ui.components.LiveStatusPill
import com.example.ui.theme.PlusJakartaSansFontFamily
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.PacificoFontFamily
import java.util.Locale

@Composable
fun HomeScreen(
    cameras: List<CameraDeviceState>,
    snapshotPaths: Map<String, String> = emptyMap(),
    watchIsRunning: Boolean = false,
    lastAlertCameraId: String? = null,
    lastAlertCaption: String? = null,
    getDecoderLadder: (String) -> HevcDecoderLadder,
    onRegisterTextureView: (String, TextureView?) -> Unit = { _, _ -> },
    onEnsureSdOnly: () -> Unit,
    onSnapshotCaptured: (String, Bitmap) -> Unit = { _, _ -> },
    onToggleMute: (String) -> Unit,
    onRetryCamera: (String) -> Unit,
    onOpenQuickView2K: (String) -> Unit,
    onOpenFullControl: (String) -> Unit,
    onOpenCameraDetect: (String) -> Unit = {},
    onToggleWatch: () -> Unit = {},
    onOpenTrace: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    val haptic = LocalHapticFeedback.current
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val onlineCount = cameras.count { it.connectionState == ConnectionState.LIVE }

    // Tell Android Startup / macrobenchmarks when interactive Home cards are drawn
    ReportDrawnWhen { cameras.isNotEmpty() }

    // Only downgrade to 360p when returning from a 2K view — never delay or re-dial cold-start SD streams
    LaunchedEffect(Unit) {
        if (cameras.any { it.activeQuality != StreamQuality.SD_360P }) {
            onEnsureSdOnly()
        }
    }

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
                start = 10.dp,
                end = 10.dp,
                top = 8.dp,
                bottom = 116.dp + navBarBottom
            ),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(R.string.welcome_title),
                            color = colors.textPrimary,
                            fontFamily = PacificoFontFamily,
                            fontWeight = FontWeight.Normal,
                            fontSize = 33.sp,
                            lineHeight = 40.sp
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(if (onlineCount > 0) colors.emerald else colors.amber)
                            )
                            Text(
                                text = "$onlineCount of ${cameras.size} online · WLAN",
                                color = colors.textSecondary,
                                fontFamily = MonoFontFamily,
                                fontWeight = FontWeight.Normal,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .height(36.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(
                                    if (watchIsRunning) {
                                        colors.emerald.copy(alpha = if (colors.isDark) 0.18f else 0.12f)
                                    } else {
                                        colors.surfaceSubtle
                                    }
                                )
                                .border(
                                    1.dp,
                                    if (watchIsRunning) colors.emerald.copy(alpha = 0.42f) else colors.hairlineStrong,
                                    RoundedCornerShape(999.dp)
                                )
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onToggleWatch()
                                }
                                .padding(horizontal = 12.dp)
                                .testTag("home_watch_toggle_chip"),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Shield,
                                    contentDescription = if (watchIsRunning) "Dual-camera Watching" else "Dual-camera Watch off",
                                    tint = if (watchIsRunning) colors.emerald else colors.textSecondary,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = if (watchIsRunning) "Watching" else "Watch",
                                    color = if (watchIsRunning) colors.emerald else colors.textPrimary,
                                    fontFamily = PlusJakartaSansFontFamily,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(colors.surfaceSubtle)
                                .border(1.dp, colors.hairlineStrong, CircleShape)
                                .clickable(onClick = onOpenTrace)
                                .testTag("open_trace_pill"),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Terminal,
                                contentDescription = stringResource(R.string.cd_open_trace),
                                tint = colors.textPrimary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            if (!lastAlertCameraId.isNullOrBlank() && !lastAlertCaption.isNullOrBlank()) {
                item(key = "home_live_alert_badge") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.amberContainer)
                            .border(1.dp, colors.amber.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onOpenCameraDetect(lastAlertCameraId)
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                            .testTag("home_live_alert_badge"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.WarningAmber,
                            contentDescription = "Live alert",
                            tint = colors.amber,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = lastAlertCaption,
                            color = colors.textPrimary,
                            fontFamily = MonoFontFamily,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "Inspect",
                            color = colors.amber,
                            fontFamily = PlusJakartaSansFontFamily,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            items(
                items = cameras,
                key = { it.id },
                contentType = { "camera_card" }
            ) { camera ->
                val camId = camera.id
                val regTv = remember(camId, onRegisterTextureView) {
                    { tv: TextureView? -> onRegisterTextureView(camId, tv) }
                }
                val snapCap = remember(camId, onSnapshotCaptured) {
                    { bmp: Bitmap -> onSnapshotCaptured(camId, bmp) }
                }
                val toggleMute = remember(camId, onToggleMute) { { onToggleMute(camId) } }
                val retryCam = remember(camId, onRetryCamera) { { onRetryCamera(camId) } }
                val openQuick = remember(camId, onOpenQuickView2K) { { onOpenQuickView2K(camId) } }
                val openCtrl = remember(camId, onOpenFullControl) { { onOpenFullControl(camId) } }
                HomeCameraCard(
                    camera = camera,
                    snapshotPath = snapshotPaths[camId],
                    decoderLadder = remember(camId) { getDecoderLadder(camId) },
                    onRegisterTextureView = regTv,
                    onSnapshotCaptured = snapCap,
                    onToggleMute = toggleMute,
                    onRetry = retryCam,
                    onTapFullscreen = openQuick,
                    onTapOpenControl = openCtrl
                )
            }
        }

        // Thin top status-bar scrim for clean edge-to-edge scrolling
        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(statusBarTop + 14.dp)
                .align(Alignment.TopCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(colors.canvas.copy(alpha = 0.94f), Color.Transparent)
                    )
                )
        )

        // Subtle bottom gradient fade behind the floating navigation pill
        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(92.dp + navBarBottom)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.Transparent,
                            colors.canvas.copy(alpha = 0.72f),
                            colors.canvas.copy(alpha = 0.96f)
                        )
                    )
                )
        )
    }
}

@Composable
private fun HomeCameraCard(
    camera: CameraDeviceState,
    snapshotPath: String?,
    decoderLadder: HevcDecoderLadder,
    onRegisterTextureView: (TextureView?) -> Unit,
    onSnapshotCaptured: (Bitmap) -> Unit,
    onToggleMute: () -> Unit,
    onRetry: () -> Unit,
    onTapFullscreen: () -> Unit,
    onTapOpenControl: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    val haptic = LocalHapticFeedback.current
    val titleCaseName = remember(camera.displayName) { formatTitleCaseCameraName(camera.displayName) }

    HairlineCard(
        shapeRadiusDp = 18,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("camera_card_${camera.id}")
    ) {
        // Card Header: Inter Medium Title Case name + compact micro-badge left, Open chevron pill right
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = titleCaseName,
                    color = colors.textPrimary,
                    fontFamily = PlusJakartaSansFontFamily,
                    fontSize = 16.5.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = (-0.2).sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                LiveStatusPill(state = camera.connectionState)
            }

            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .height(30.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.surfaceSubtle)
                    .border(1.dp, colors.hairlineStrong, RoundedCornerShape(999.dp))
                    .clickable(onClick = onTapOpenControl)
                    .padding(start = 11.dp, end = 6.dp)
                    .testTag("open_control_pill_${camera.id}"),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(1.dp)
                ) {
                    Text(
                        text = stringResource(R.string.open_label),
                        color = colors.textPrimary,
                        fontFamily = PlusJakartaSansFontFamily,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = null,
                        tint = colors.textPrimary,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
        }

        // Unobstructed 16:9 Live Feed Viewport (bigger feed: 6dp inner padding, 12dp radius)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp)
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onTapFullscreen)
                .testTag("feed_viewport_${camera.id}")
        ) {
            LiveCameraSurface(
                camera = camera,
                decoderLadder = decoderLadder,
                snapshotPath = snapshotPath,
                onSnapshotCaptured = onSnapshotCaptured,
                onRetry = onRetry,
                showDecoderBadge = false,
                onRegisterTextureView = onRegisterTextureView,
                modifier = Modifier.fillMaxSize()
            )
        }

        // Card Footer: Cobalt time pill + smart decoder/fps/KB/s/latency row left, tight Mute & Fullscreen right
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CameraTimestampPill(
                    timestampText = { camera.lastTimestampText.ifBlank { "--:--:--" } }
                )
                CameraSmartTelemetryRow(
                    camera = camera,
                    modifier = Modifier.weight(1f)
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onToggleMute()
                    },
                    modifier = Modifier.testTag("mute_button_${camera.id}")
                ) {
                    Icon(
                        imageVector = if (camera.isMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                        contentDescription = stringResource(R.string.cd_mute_toggle),
                        tint = colors.textPrimary,
                        modifier = Modifier.size(19.dp)
                    )
                }
                IconButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onTapFullscreen()
                    },
                    modifier = Modifier.testTag("expand_button_${camera.id}")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Fullscreen,
                        contentDescription = stringResource(R.string.cd_expand_view),
                        tint = colors.textPrimary,
                        modifier = Modifier.size(21.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun CameraTimestampPill(
    timestampText: () -> String,
    modifier: Modifier = Modifier
) {
    val colors = MiCamThemeTokens.colors
    val pillBg = if (colors.isDark) Color(0xFF10243A) else Color(0xFFE6F0FA)
    val pillBorder = if (colors.isDark) Color(0xFF1F4369) else Color(0xFFC4DCF5)
    val pillText = if (colors.isDark) Color(0xFF8CC2FF) else Color(0xFF165A9E)
    Text(
        text = timestampText(),
        color = pillText,
        maxLines = 1,
        style = TextStyle(
            fontFamily = MonoFontFamily,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            fontFeatureSettings = "tnum"
        ),
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(pillBg)
            .border(1.dp, pillBorder, RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 3.dp)
    )
}

@Composable
private fun CameraSmartTelemetryRow(
    camera: CameraDeviceState,
    modifier: Modifier = Modifier
) {
    val colors = MiCamThemeTokens.colors
    val t = camera.telemetry
    if (camera.connectionState != ConnectionState.LIVE) {
        Text(
            text = "${camera.connectionState.name.lowercase().replaceFirstChar { it.uppercase() }} · ${camera.transportMode.label}",
            color = colors.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                fontFamily = MonoFontFamily,
                fontSize = 10.sp,
                fontWeight = FontWeight.Normal
            ),
            modifier = modifier
        )
        return
    }

    val isHw = t.isHwDecoder
    val chipBg = when {
        isHw -> colors.surfaceSubtle
        colors.isDark -> Color(0xFF332610)
        else -> Color(0xFFFEF3C7)
    }
    val chipBorder = when {
        isHw -> colors.hairline
        colors.isDark -> Color(0xFF78521A)
        else -> Color(0xFFFCD34D)
    }
    val chipText = when {
        isHw -> colors.emerald
        colors.isDark -> Color(0xFFFCD34D)
        else -> Color(0xFF92400E)
    }

    val latencyColor = when {
        t.latencyMs <= 0 -> colors.textSecondary
        t.latencyMs < 250 -> colors.emerald
        t.latencyMs <= 600 -> colors.amber
        else -> colors.crimson
    }
    val kbPerSec = (t.bitrateKbps / 8f).coerceAtLeast(0f)
    val kbPerSecText = when {
        kbPerSec <= 0f -> "0 KB/s"
        kbPerSec < 10f -> "${"%.1f".format(Locale.US, kbPerSec)} KB/s"
        else -> "${"%.0f".format(Locale.US, kbPerSec)} KB/s"
    }
    val fpsInt = t.fps.toInt().coerceAtLeast(0)

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(
            text = "${camera.activeQuality.label} ${if (isHw) "HW" else "SW"}",
            color = chipText,
            maxLines = 1,
            style = TextStyle(
                fontFamily = MonoFontFamily,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Medium,
                fontFeatureSettings = "tnum"
            ),
            modifier = Modifier
                .clip(RoundedCornerShape(5.dp))
                .background(chipBg)
                .border(0.75.dp, chipBorder, RoundedCornerShape(5.dp))
                .padding(horizontal = 4.dp, vertical = 2.dp)
        )
        Text(
            text = buildAnnotatedString {
                append("$fpsInt fps · $kbPerSecText")
                if (t.latencyMs > 0) {
                    append(" · ")
                    withStyle(SpanStyle(color = latencyColor, fontWeight = FontWeight.Medium)) {
                        append("${t.latencyMs} ms")
                    }
                }
            },
            color = colors.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                fontFamily = MonoFontFamily,
                fontSize = 9.5.sp,
                fontFeatureSettings = "tnum"
            ),
            modifier = Modifier.weight(1f)
        )
    }
}

