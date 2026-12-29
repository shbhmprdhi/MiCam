package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.ConnectionState
import com.example.ui.theme.HudGlassBorder
import com.example.ui.theme.HudGlassDark
import com.example.ui.theme.PlusJakartaSansFontFamily
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import kotlin.math.roundToInt

@Composable
fun HairlineCard(
    modifier: Modifier = Modifier,
    shapeRadiusDp: Int = 22,
    backgroundColor: Color = MiCamThemeTokens.colors.surface,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = MiCamThemeTokens.colors
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(shapeRadiusDp.dp),
        color = backgroundColor,
        border = BorderStroke(1.dp, colors.hairline),
        tonalElevation = 0.dp
    ) {
        Column(content = content)
    }
}

@Composable
fun LiveStatusPill(
    state: ConnectionState,
    modifier: Modifier = Modifier
) {
    val colors = MiCamThemeTokens.colors
    val shouldPulse = state != ConnectionState.OFFLINE
    val pulseState = if (shouldPulse) {
        val infinite = rememberInfiniteTransition(label = "status_pulse")
        infinite.animateFloat(
            initialValue = 0.40f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(
                    durationMillis = if (state == ConnectionState.RECONNECTING) 600 else 1300,
                    easing = LinearEasing
                ),
                repeatMode = RepeatMode.Reverse
            ),
            label = "pulse_alpha"
        )
    } else null

    val (dotColor, bgColor, textColor, label) = when (state) {
        ConnectionState.LIVE -> Quad(colors.emerald, colors.emerald.copy(alpha = if (colors.isDark) 0.16f else 0.11f), colors.emerald, stringResource(R.string.status_live))
        ConnectionState.RECONNECTING -> Quad(colors.amber, colors.amber.copy(alpha = if (colors.isDark) 0.18f else 0.12f), colors.amber, stringResource(R.string.status_reconnecting))
        ConnectionState.OFFLINE -> Quad(colors.crimson, colors.crimson.copy(alpha = if (colors.isDark) 0.18f else 0.11f), colors.crimson, stringResource(R.string.status_offline))
    }

    Row(
        modifier = modifier
            .height(19.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(bgColor)
            .padding(horizontal = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(
            modifier = Modifier
                .size(5.dp)
                .graphicsLayer {
                    // Draw-phase only alpha update: zero parent recomposition at 90 Hz
                    alpha = pulseState?.value ?: 1f
                }
                .clip(CircleShape)
                .background(dotColor)
        )
        Text(
            text = label,
            color = textColor,
            fontFamily = MonoFontFamily,
            fontSize = 9.5.sp,
            lineHeight = 12.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.4.sp,
            maxLines = 1,
            style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum")
        )
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

@Composable
fun ProfileAvatarButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    showUpdateDot: Boolean = false
) {
    val colors = MiCamThemeTokens.colors
    Box(
        modifier = modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .testTag("profile_avatar_button"),
        contentAlignment = Alignment.Center
    ) {
        Image(
            painter = painterResource(id = R.drawable.img_profile_avatar),
            contentDescription = stringResource(R.string.cd_profile_avatar),
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .border(1.5.dp, colors.hairlineStrong, CircleShape)
        )
        if (showUpdateDot) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 6.dp, end = 6.dp)
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(colors.canvas)
                    .padding(1.5.dp)
                    .clip(CircleShape)
                    .background(colors.emerald)
            )
        }
    }
}

enum class MiCamBottomTab(
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
) {
    HOME(R.string.tab_home, Icons.Filled.Home, Icons.Outlined.Home, "nav_tab_home"),
    TIMELINE(R.string.tab_timeline, Icons.Filled.Timeline, Icons.Outlined.Timeline, "nav_tab_timeline"),
    BACKUP(R.string.tab_backup, Icons.Filled.CloudUpload, Icons.Outlined.CloudUpload, "nav_tab_backup"),
    LABS(R.string.tab_labs, Icons.Filled.Science, Icons.Outlined.Science, "nav_tab_labs")
}

private data class TabBounds(val leftPx: Float, val widthPx: Float)

/**
 * Google Photos-style split floating bottom navigation bar:
 * - Main 4-tab pill (Home, Timeline, Backup, Labs) with spring-animated sliding capsule
 * - Detached matching circular Profile/Settings avatar button on the right with optional update dot
 */
@Composable
fun FloatingPillNavBar(
    selectedTab: MiCamBottomTab,
    onSelectTab: (MiCamBottomTab) -> Unit,
    modifier: Modifier = Modifier,
    onOpenSettings: () -> Unit = {},
    hasAppUpdate: Boolean = false
) {
    val colors = MiCamThemeTokens.colors
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current

    val tabBounds = remember { mutableStateMapOf<MiCamBottomTab, TabBounds>() }
    val activeBounds = tabBounds[selectedTab]
    var hasInitialMeasurement by remember { mutableStateOf(false) }

    val targetOffsetDp = activeBounds?.let { with(density) { it.leftPx.toDp() } } ?: 0.dp
    val targetWidthDp = activeBounds?.let { with(density) { it.widthPx.toDp() } } ?: 0.dp

    val animatedOffsetX by animateDpAsState(
        targetValue = targetOffsetDp,
        animationSpec = if (hasInitialMeasurement) {
            spring(dampingRatio = 0.86f, stiffness = 520f)
        } else {
            tween(durationMillis = 0)
        },
        label = "nav_pill_offset_x"
    )
    val animatedWidth by animateDpAsState(
        targetValue = targetWidthDp,
        animationSpec = if (hasInitialMeasurement) {
            spring(dampingRatio = 0.86f, stiffness = 520f)
        } else {
            tween(durationMillis = 0)
        },
        label = "nav_pill_width"
    )

    if (activeBounds != null && !hasInitialMeasurement) {
        hasInitialMeasurement = true
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.navigationBars)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = colors.pillNavBg,
                border = BorderStroke(1.dp, colors.hairlineStrong),
                shadowElevation = if (colors.isDark) 0.dp else 8.dp
            ) {
                Box(
                    modifier = Modifier
                        .padding(horizontal = 5.dp, vertical = 5.dp)
                        .animateContentSize(
                            animationSpec = spring(dampingRatio = 0.88f, stiffness = 520f)
                        )
                ) {
                    // Shared sliding pill indicator behind the tab row
                    if (activeBounds != null && animatedWidth > 0.dp) {
                        Box(
                            modifier = Modifier
                                .offset {
                                    IntOffset(
                                        x = with(density) { animatedOffsetX.toPx() }.roundToInt(),
                                        y = 0
                                    )
                                }
                                .width(animatedWidth)
                                .height(44.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(colors.accentPrimary)
                        )
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        MiCamBottomTab.entries.forEach { tab ->
                            val isSelected = tab == selectedTab
                            val contentColor by animateColorAsState(
                                targetValue = if (isSelected) colors.onAccentPrimary else colors.textSecondary,
                                animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing),
                                label = "nav_pill_fg"
                            )
                            val iconScale by animateFloatAsState(
                                targetValue = if (isSelected) 1.06f else 1f,
                                animationSpec = spring(dampingRatio = 0.6f, stiffness = 500f),
                                label = "nav_icon_scale"
                            )

                            Row(
                                modifier = Modifier
                                    .height(44.dp)
                                    .onGloballyPositioned { coords ->
                                        val left = coords.positionInParent().x
                                        val width = coords.size.width.toFloat()
                                        val existing = tabBounds[tab]
                                        if (existing == null || existing.leftPx != left || existing.widthPx != width) {
                                            tabBounds[tab] = TabBounds(left, width)
                                        }
                                    }
                                    .clip(RoundedCornerShape(999.dp))
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = ripple(bounded = true, color = colors.textPrimary.copy(alpha = 0.14f))
                                    ) {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onSelectTab(tab)
                                    }
                                    .padding(horizontal = if (isSelected) 13.dp else 11.dp)
                                    .testTag(tab.testTag),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = if (isSelected) tab.selectedIcon else tab.unselectedIcon,
                                    contentDescription = stringResource(tab.labelRes),
                                    tint = contentColor,
                                    modifier = Modifier
                                        .size(19.dp)
                                        .graphicsLayer {
                                            scaleX = iconScale
                                            scaleY = iconScale
                                        }
                                )
                                AnimatedVisibility(
                                    visible = isSelected,
                                    enter = fadeIn(tween(140)) + expandHorizontally(
                                        animationSpec = spring(dampingRatio = 0.88f, stiffness = 520f),
                                        expandFrom = Alignment.Start
                                    ),
                                    exit = fadeOut(tween(80)) + shrinkHorizontally(
                                        animationSpec = spring(dampingRatio = 0.9f, stiffness = 560f),
                                        shrinkTowards = Alignment.Start
                                    )
                                ) {
                                    Text(
                                        text = stringResource(tab.labelRes),
                                        color = contentColor,
                                        fontFamily = PlusJakartaSansFontFamily,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        modifier = Modifier.padding(start = 5.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Detached circular Profile/Settings avatar button matching pill height & surface
            Surface(
                shape = CircleShape,
                color = colors.pillNavBg,
                border = BorderStroke(1.dp, colors.hairlineStrong),
                shadowElevation = if (colors.isDark) 0.dp else 8.dp,
                modifier = Modifier.size(54.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = ripple(bounded = true, color = colors.textPrimary.copy(alpha = 0.14f))
                        ) {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onOpenSettings()
                        }
                        .testTag("profile_avatar_button"),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.img_profile_avatar),
                        contentDescription = stringResource(R.string.cd_profile_avatar),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .border(1.dp, colors.hairlineStrong, CircleShape)
                    )
                    if (hasAppUpdate) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 7.dp, end = 7.dp)
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(colors.pillNavBg)
                                .padding(1.5.dp)
                                .clip(CircleShape)
                                .background(colors.emerald)
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun StatsForNerdsOverlay(
    camera: CameraDeviceState,
    modifier: Modifier = Modifier
) {
    val t = camera.telemetry
    val latencyColor = when {
        t.latencyMs <= 0 -> Color(0xFFE6E8EC)
        t.latencyMs < 250 -> Color(0xFF6EE7B7)
        t.latencyMs <= 600 -> Color(0xFFFCD34D)
        else -> Color(0xFFFCA5A5)
    }
    val lineStyle = MaterialTheme.typography.labelSmall.copy(
        fontFamily = MonoFontFamily,
        fontFeatureSettings = "tnum",
        fontSize = 10.sp,
        lineHeight = 14.sp,
        color = Color(0xFFE6E8EC)
    )
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(HudGlassDark)
            .border(1.dp, HudGlassBorder, RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .width(256.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = "STATS FOR NERDS • ${camera.displayName.uppercase()}",
            color = Color(0xFF6EE7B7),
            fontFamily = MonoFontFamily,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(1.dp))
        Text("Model     ${camera.model} (${camera.firmware})", style = lineStyle)
        Text("Stream    ${camera.activeQuality.width}×${camera.activeQuality.height} @ ${"%.1f".format(t.fps)} fps", style = lineStyle)
        Text(
            text = "Latency   ${t.latencyMs} ms RTT",
            style = lineStyle.copy(color = latencyColor)
        )
        Text("Transport ${camera.transportMode.label} • ${camera.lanIp}", style = lineStyle)
        Text("RX/Ring   ${t.bytesReceived / 1024} KB • ${t.ringBufferUsedSlots}/${t.ringBufferCapacity} slots", style = lineStyle)
        if (t.droppedFrames > 0 || t.cs2DroppedPackets > 0L) {
            Text(
                text = "Drops     ${t.droppedFrames} frames • ${t.cs2DroppedPackets} pkts",
                style = lineStyle.copy(color = Color(0xFFFCD34D))
            )
        }
        Text("Decoder   ${t.decoderName} (${if (t.isHwDecoder) "HW" else "SW"}/S${t.decoderStage})", style = lineStyle)
        Text("HEVC Gate csd-0=${if (t.csd0Ready) "ready" else "wait"} • Thermal ${t.thermalStatus}", style = lineStyle)
        if (!t.lastError.isNullOrBlank()) {
            Text("Last Err  ${t.lastError.take(36)}", style = lineStyle.copy(color = Color(0xFFFCA5A5)))
        }
    }
}

