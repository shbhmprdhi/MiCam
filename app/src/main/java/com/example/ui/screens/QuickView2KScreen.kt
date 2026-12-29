package com.example.ui.screens

import android.app.Activity
import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Analytics
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.R
import com.example.core.media.HevcDecoderLadder
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.ConnectionState
import com.example.core.protocol.StreamQuality
import com.example.core.protocol.formatTitleCaseCameraName
import com.example.ui.components.LiveCameraSurface
import com.example.ui.components.StatsForNerdsOverlay
import com.example.ui.components.VideoScaleMode
import com.example.ui.theme.PlusJakartaSansFontFamily
import com.example.ui.theme.MonoFontFamily
import kotlinx.coroutines.launch

private val SmokedGlassBg = Color.Black.copy(alpha = 0.56f)
private val SmokedGlassBorder = Color.White.copy(alpha = 0.14f)
private val HudPillHeight = 40.dp

/**
 * Forced-landscape 2K (2304x1296) Quick View with unified 40.dp smoked-glass pills
 * inside `WindowInsets.displayCutout.union(WindowInsets.systemBars)`.
 */
@Composable
fun QuickView2KScreen(
    cameras: List<CameraDeviceState>,
    initialCameraId: String,
    isInPipMode: Boolean,
    getDecoderLadder: (String) -> HevcDecoderLadder,
    onEnter2K: (String) -> Unit,
    onToggleMute: (String) -> Unit,
    onToggleQuality: (String) -> Unit,
    onRetryCamera: (String) -> Unit,
    onRequestPip: (CameraDeviceState) -> Unit,
    onOpenFullControl: (String) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val coroutineScope = rememberCoroutineScope()
    val hudInsets = WindowInsets.displayCutout.union(WindowInsets.systemBars)

    val initialIndex = remember(initialCameraId, cameras.size) {
        cameras.indexOfFirst { it.id == initialCameraId }.coerceAtLeast(0)
    }
    val pagerState = rememberPagerState(
        initialPage = initialIndex,
        pageCount = { cameras.size.coerceAtLeast(1) }
    )
    val safeIndex = if (cameras.isNotEmpty()) pagerState.currentPage.coerceIn(0, cameras.lastIndex) else 0
    val activeCamera = cameras.getOrNull(safeIndex)

    var showHud by remember { mutableStateOf(true) }
    var showStats by remember { mutableStateOf(false) }
    var scaleMode by remember { mutableStateOf(VideoScaleMode.FIT) }
    val pageScales = remember { mutableStateMapOf<String, Float>() }
    val currentScale = activeCamera?.let { pageScales[it.id] ?: 1f } ?: 1f

    // Force landscape + immersive bars while inside 2K Quick View (restore portrait on exit)
    DisposableEffect(Unit) {
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        val window = activity?.window
        if (window != null) {
            val ctrl = WindowCompat.getInsetsController(window, window.decorView)
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            if (window != null) {
                WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    LaunchedEffect(activeCamera?.id) {
        activeCamera?.let { onEnter2K(it.id) }
    }

    BackHandler(onBack = onBack)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (cameras.isNotEmpty()) {
            HorizontalPager(
                state = pagerState,
                beyondViewportPageCount = 1,
                userScrollEnabled = !isInPipMode && currentScale <= 1.05f,
                key = { page -> cameras[page].id },
                modifier = Modifier.fillMaxSize()
            ) { page ->
                val cam = cameras[page]
                var scale by remember(cam.id) { mutableFloatStateOf(1f) }
                var offset by remember(cam.id) { mutableStateOf(Offset.Zero) }
                val ladder = remember(cam.id) { getDecoderLadder(cam.id) }

                LaunchedEffect(scale) {
                    pageScales[cam.id] = scale
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(isInPipMode, cam.id) {
                            if (!isInPipMode) {
                                detectTapGestures(
                                    onTap = { showHud = !showHud },
                                    onDoubleTap = {
                                        when {
                                            scale > 1.2f -> {
                                                scale = 1f
                                                offset = Offset.Zero
                                                scaleMode = VideoScaleMode.FIT
                                            }
                                            scaleMode == VideoScaleMode.FIT -> {
                                                scaleMode = VideoScaleMode.FILL
                                                scale = 1f
                                                offset = Offset.Zero
                                            }
                                            else -> {
                                                scale = 2.0f
                                            }
                                        }
                                    }
                                )
                            }
                        }
                        .pointerInput(isInPipMode, cam.id) {
                            if (!isInPipMode) {
                                detectTransformGestures { _, pan, zoom, _ ->
                                    val newScale = (scale * zoom).coerceIn(1f, 5f)
                                    scale = newScale
                                    offset = if (newScale > 1.02f) {
                                        Offset(
                                            x = (offset.x + pan.x).coerceIn(-750f * (newScale - 1f), 750f * (newScale - 1f)),
                                            y = (offset.y + pan.y).coerceIn(-450f * (newScale - 1f), 450f * (newScale - 1f))
                                        )
                                    } else {
                                        Offset.Zero
                                    }
                                }
                            }
                        }
                ) {
                    LiveCameraSurface(
                        camera = cam,
                        decoderLadder = ladder,
                        onRetry = { onRetryCamera(cam.id) },
                        showStatusOverlay = !isInPipMode,
                        showDecoderBadge = false,
                        scaleMode = scaleMode,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer(
                                scaleX = scale,
                                scaleY = scale,
                                translationX = offset.x,
                                translationY = offset.y
                            )
                    )
                }
            }
        }

        // Toggleable Stats for Nerds dark-glass overlay
        if (!isInPipMode && activeCamera != null) {
            AnimatedVisibility(
                visible = showStats,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .windowInsetsPadding(hudInsets)
                    .padding(start = 16.dp, bottom = 68.dp)
            ) {
                StatsForNerdsOverlay(camera = activeCamera)
            }
        }

        // Unified 40.dp Smoked-Glass HUD (hidden inside PiP mode)
        AnimatedVisibility(
            visible = !isInPipMode && showHud && activeCamera != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            val cam = activeCamera ?: return@AnimatedVisibility
            val titleCaseName = remember(cam.displayName) { formatTitleCaseCameraName(cam.displayName) }
            val isSwitchingQuality = cam.warmHandoffSecondsLeft > 0
            val is2K = cam.activeQuality == StreamQuality.UHD_2K

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(hudInsets)
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            ) {
                // Top Bar: Back + [Camera • LIVE] + standalone [360p | 2K] left, Open › right
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(HudPillHeight)
                                .clip(CircleShape)
                                .background(SmokedGlassBg)
                                .border(1.dp, SmokedGlassBorder, CircleShape)
                                .clickable(onClick = onBack)
                                .testTag("quickview_back_button"),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = stringResource(R.string.cd_back),
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        // [Ground Floor • LIVE] pill
                        val statusDotColor = when (cam.connectionState) {
                            ConnectionState.LIVE -> Color(0xFF34D399)
                            ConnectionState.RECONNECTING -> Color(0xFFFBBF24)
                            ConnectionState.OFFLINE -> Color(0xFFF87171)
                        }
                        val statusLabel = when (cam.connectionState) {
                            ConnectionState.LIVE -> stringResource(R.string.status_live)
                            ConnectionState.RECONNECTING -> stringResource(R.string.status_reconnecting)
                            ConnectionState.OFFLINE -> stringResource(R.string.status_offline)
                        }
                        Row(
                            modifier = Modifier
                                .height(HudPillHeight)
                                .clip(CircleShape)
                                .background(SmokedGlassBg)
                                .border(1.dp, SmokedGlassBorder, CircleShape)
                                .padding(horizontal = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = titleCaseName,
                                color = Color.White,
                                fontFamily = PlusJakartaSansFontFamily,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(statusDotColor.copy(alpha = 0.16f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(5.dp)
                                        .clip(CircleShape)
                                        .background(statusDotColor)
                                )
                                Text(
                                    text = statusLabel,
                                    color = statusDotColor,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    letterSpacing = 0.35.sp,
                                    maxLines = 1
                                )
                            }
                        }

                        // Standalone [360p | 2K] segmented switch pill with inline switching spinner
                        Row(
                            modifier = Modifier
                                .height(HudPillHeight)
                                .clip(CircleShape)
                                .background(SmokedGlassBg)
                                .border(1.dp, SmokedGlassBorder, CircleShape)
                                .padding(3.dp)
                                .testTag("quickview_quality_toggle"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            val sdSelected = !is2K || isSwitchingQuality
                            Box(
                                modifier = Modifier
                                    .height(34.dp)
                                    .clip(CircleShape)
                                    .background(if (sdSelected) Color.White.copy(alpha = 0.20f) else Color.Transparent)
                                    .clickable {
                                        if (!sdSelected) onToggleQuality(cam.id)
                                    }
                                    .padding(horizontal = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "360p",
                                    color = if (sdSelected) Color.White else Color.White.copy(alpha = 0.62f),
                                    fontFamily = MonoFontFamily,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .height(34.dp)
                                    .clip(CircleShape)
                                    .background(if (!sdSelected) Color(0xFF10B981).copy(alpha = 0.28f) else Color.Transparent)
                                    .border(
                                        width = if (!sdSelected) 1.dp else 0.dp,
                                        color = if (!sdSelected) Color(0xFF34D399).copy(alpha = 0.50f) else Color.Transparent,
                                        shape = CircleShape
                                    )
                                    .clickable {
                                        if (sdSelected && !isSwitchingQuality) onToggleQuality(cam.id)
                                    }
                                    .padding(horizontal = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    if (isSwitchingQuality) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(11.dp),
                                            strokeWidth = 1.6.dp,
                                            color = Color(0xFFFCD34D)
                                        )
                                    }
                                    Text(
                                        text = "2K",
                                        color = when {
                                            isSwitchingQuality -> Color(0xFFFCD34D)
                                            !sdSelected -> Color(0xFF6EE7B7)
                                            else -> Color.White.copy(alpha = 0.62f)
                                        },
                                        fontFamily = MonoFontFamily,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }

                    // Top-right Open › pill (40.dp, Title Case, rounded ChevronRight)
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .height(HudPillHeight)
                            .clip(CircleShape)
                            .background(SmokedGlassBg)
                            .border(1.dp, SmokedGlassBorder, CircleShape)
                            .clickable { onOpenFullControl(cam.id) }
                            .padding(start = 14.dp, end = 8.dp)
                            .testTag("quickview_open_control_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.open_label),
                                color = Color.White,
                                fontFamily = PlusJakartaSansFontFamily,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(17.dp)
                            )
                        }
                    }
                }

                // Bottom-Left Camera Switcher Pill aligned to 40.dp
                if (cameras.size > 1) {
                    val nextIndex = (safeIndex + 1) % cameras.size
                    val nextCamName = formatTitleCaseCameraName(
                        cameras.getOrNull(nextIndex)?.displayName ?: "Next"
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .minimumInteractiveComponentSize()
                            .height(HudPillHeight)
                            .clip(CircleShape)
                            .background(SmokedGlassBg)
                            .border(1.dp, SmokedGlassBorder, CircleShape)
                            .clickable {
                                coroutineScope.launch {
                                    pagerState.animateScrollToPage(nextIndex)
                                }
                            }
                            .padding(horizontal = 13.dp)
                            .testTag("quickview_switch_camera_btn"),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SwapHoriz,
                                contentDescription = "Switch camera to $nextCamName",
                                tint = Color.White,
                                modifier = Modifier.size(16.dp)
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                cameras.forEachIndexed { idx, _ ->
                                    Box(
                                        modifier = Modifier
                                            .height(4.dp)
                                            .width(if (idx == safeIndex) 12.dp else 4.dp)
                                            .clip(CircleShape)
                                            .background(if (idx == safeIndex) Color.White else Color.White.copy(alpha = 0.38f))
                                    )
                                }
                            }
                            Text(
                                text = nextCamName,
                                color = Color.White,
                                fontFamily = PlusJakartaSansFontFamily,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                }

                // Bottom-Right (left -> right): [Fit | PiP | Stats] pill · standalone Mute · standalone Fullscreen exit
                Row(
                    modifier = Modifier.align(Alignment.BottomEnd),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .height(HudPillHeight)
                            .clip(CircleShape)
                            .background(SmokedGlassBg)
                            .border(1.dp, SmokedGlassBorder, CircleShape)
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .height(34.dp)
                                .clip(CircleShape)
                                .clickable {
                                    scaleMode = if (scaleMode == VideoScaleMode.FIT) VideoScaleMode.FILL else VideoScaleMode.FIT
                                }
                                .padding(horizontal = 9.dp)
                                .testTag("quickview_scale_toggle"),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.AspectRatio,
                                contentDescription = if (scaleMode == VideoScaleMode.FIT) "Fit mode active, switch to Fill" else "Fill mode active, switch to Fit",
                                tint = if (scaleMode == VideoScaleMode.FILL) Color(0xFF6EE7B7) else Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(34.dp)
                                .clip(CircleShape)
                                .clickable { onRequestPip(cam) }
                                .testTag("quickview_pip_button"),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PictureInPictureAlt,
                                contentDescription = stringResource(R.string.cd_enter_pip),
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(34.dp)
                                .clip(CircleShape)
                                .clickable { showStats = !showStats }
                                .testTag("quickview_stats_button"),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Analytics,
                                contentDescription = stringResource(R.string.cd_stats_overlay),
                                tint = if (showStats) Color(0xFF6EE7B7) else Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    // Standalone Mute/Unmute (40.dp)
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(HudPillHeight)
                            .clip(CircleShape)
                            .background(SmokedGlassBg)
                            .border(1.dp, SmokedGlassBorder, CircleShape)
                            .clickable { onToggleMute(cam.id) }
                            .testTag("quickview_mute_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (cam.isMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                            contentDescription = stringResource(R.string.cd_mute_toggle),
                            tint = Color.White,
                            modifier = Modifier.size(19.dp)
                        )
                    }

                    // Standalone Fullscreen exit toggle (40.dp, rightmost)
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(HudPillHeight)
                            .clip(CircleShape)
                            .background(SmokedGlassBg)
                            .border(1.dp, SmokedGlassBorder, CircleShape)
                            .clickable(onClick = onBack)
                            .testTag("quickview_exit_fullscreen_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FullscreenExit,
                            contentDescription = "Exit fullscreen",
                            tint = Color.White,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }
    }
}

