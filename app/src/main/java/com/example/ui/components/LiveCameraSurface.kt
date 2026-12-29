package com.example.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.media.HevcDecoderLadder
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.ConnectionState
import com.example.ui.theme.HudGlassBorder
import com.example.ui.theme.HudGlassDark
import com.example.ui.theme.MonoFontFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

enum class VideoScaleMode(val label: String) {
    FIT("Fit"),
    FILL("Fill")
}

/**
 * Pure helper computing a centered aspect-preserving Matrix for a TextureView.
 * FIT shows 100% of the 16:9 frame with clean black pillarboxes/letterboxes.
 * FILL center-crops to fill the entire viewport.
 */
private fun applyTextureAspectTransform(
    tv: TextureView,
    videoWidth: Int,
    videoHeight: Int,
    mode: VideoScaleMode
) {
    val viewW = tv.width.toFloat()
    val viewH = tv.height.toFloat()
    if (viewW <= 0f || viewH <= 0f || videoWidth <= 0 || videoHeight <= 0) return

    val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()
    val viewAspect = viewW / viewH

    val scaleX: Float
    val scaleY: Float
    if (mode == VideoScaleMode.FIT) {
        if (videoAspect > viewAspect) {
            scaleX = 1f
            scaleY = viewAspect / videoAspect
        } else {
            scaleX = videoAspect / viewAspect
            scaleY = 1f
        }
    } else {
        if (videoAspect > viewAspect) {
            scaleX = videoAspect / viewAspect
            scaleY = 1f
        } else {
            scaleX = 1f
            scaleY = viewAspect / videoAspect
        }
    }
    val matrix = Matrix()
    matrix.setScale(scaleX, scaleY, viewW / 2f, viewH / 2f)
    tv.setTransform(matrix)
}

/**
 * Real MediaCodec HEVC video viewport backed by a TextureView (zero fake/simulated images).
 * - Uses identity-checked `detachSurface(expectedSurface)` so offscreen pager pages never detach
 *   the active camera's Surface.
 * - Supports aspect-preserving FIT (default, full 16:9) and FILL scaling.
 * - Zero MediaCodec or file I/O inside `onSurfaceTextureUpdated` or composable bodies.
 */
@Composable
fun LiveCameraSurface(
    camera: CameraDeviceState,
    decoderLadder: HevcDecoderLadder,
    modifier: Modifier = Modifier,
    scaleMode: VideoScaleMode = VideoScaleMode.FIT,
    snapshotPath: String? = null,
    onSnapshotCaptured: ((Bitmap) -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
    showStatusOverlay: Boolean = true,
    showDecoderBadge: Boolean = true,
    onRegisterTextureView: ((TextureView?) -> Unit)? = null
) {
    val decoderState by decoderLadder.state.collectAsStateWithLifecycle()
    var boundSurface by remember(camera.id) { mutableStateOf<Surface?>(null) }
    var textureViewRef by remember(camera.id) { mutableStateOf<TextureView?>(null) }
    var lastSnapCapturedMs by remember(camera.id) { mutableLongStateOf(0L) }

    val videoW = if (decoderState.videoWidth > 0) decoderState.videoWidth else 16
    val videoH = if (decoderState.videoHeight > 0) decoderState.videoHeight else 9

    // Keep TextureView aspect matrix synced whenever video resolution or Fit/Fill changes
    LaunchedEffect(textureViewRef, videoW, videoH, scaleMode) {
        textureViewRef?.let { tv ->
            applyTextureAspectTransform(tv, videoW, videoH, scaleMode)
        }
    }

    // Consider frame visually clean once decoder is rendering and greenPct is confirmed <= 15%
    // (or before first probe finishes on warm steady-state streams).
    val cleanFrameReady = decoderState.isRendering &&
        (decoderState.lastGreenPct < 0f || decoderState.lastGreenPct <= 15f)
    val liveOverlayFadeAlpha by animateFloatAsState(
        targetValue = if (cleanFrameReady) 0f else 1f,
        animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing),
        label = "live_feed_clean_fade"
    )
    val keepSnapshotLoaded = !cleanFrameReady || liveOverlayFadeAlpha > 0.01f

    // Decode last real cached JPEG snapshot off the main thread in RGB_565 (half the RAM),
    // and release it once the clean live frame fade-out completes.
    val cachedSnapshot by produceState<Bitmap?>(
        initialValue = null,
        key1 = snapshotPath,
        key2 = keepSnapshotLoaded
    ) {
        value = if (!keepSnapshotLoaded || snapshotPath.isNullOrBlank()) {
            null
        } else {
            withContext(Dispatchers.IO) {
                runCatching {
                    val file = File(snapshotPath)
                    if (file.exists() && file.length() > 0L) {
                        val opts = BitmapFactory.Options().apply {
                            inPreferredConfig = Bitmap.Config.RGB_565
                        }
                        BitmapFactory.decodeFile(file.absolutePath, opts)
                    } else null
                }.getOrNull()
            }
        }
    }

    // Periodically persist a real rendered thumbnail (480x270) at most once per 60s
    LaunchedEffect(decoderState.isRendering, camera.id, onSnapshotCaptured) {
        if (decoderState.isRendering && onSnapshotCaptured != null) {
            val now = System.currentTimeMillis()
            if (now - lastSnapCapturedMs >= 60_000L) {
                delay(350L)
                val tv = textureViewRef
                if (tv != null && tv.isAvailable && tv.width > 0 && tv.height > 0) {
                    val bmp = runCatching { tv.getBitmap(480, 270) }.getOrNull()
                    if (bmp != null) {
                        lastSnapCapturedMs = System.currentTimeMillis()
                        onSnapshotCaptured(bmp)
                    }
                }
            }
        }
    }

    DisposableEffect(camera.id, decoderLadder) {
        onDispose {
            decoderLadder.isSurfaceCurrentlyVisible = false
            onRegisterTextureView?.invoke(null)
            val surf = boundSurface
            if (surf != null) {
                decoderLadder.detachSurface(surf)
                surf.release()
                boundSurface = null
            }
            textureViewRef = null
        }
    }

    Box(modifier = modifier.background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                TextureView(ctx).apply {
                    isOpaque = true
                    textureViewRef = this
                    onRegisterTextureView?.invoke(this)
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                            boundSurface?.let { prev ->
                                decoderLadder.detachSurface(prev)
                                prev.release()
                            }
                            val surface = Surface(st)
                            boundSurface = surface
                            applyTextureAspectTransform(this@apply, videoW, videoH, scaleMode)
                            if (surface.isValid) {
                                decoderLadder.isSurfaceCurrentlyVisible = true
                                decoderLadder.bindSurface(
                                    surface,
                                    camera.activeQuality.width,
                                    camera.activeQuality.height
                                )
                            }
                        }

                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                            applyTextureAspectTransform(this@apply, videoW, videoH, scaleMode)
                            val surface = boundSurface
                            if (surface != null && surface.isValid) {
                                decoderLadder.isSurfaceCurrentlyVisible = true
                                decoderLadder.bindSurface(surface, 0, 0)
                            }
                        }

                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                            decoderLadder.isSurfaceCurrentlyVisible = false
                            val surface = boundSurface
                            if (surface != null) {
                                decoderLadder.detachSurface(surface)
                                surface.release()
                                boundSurface = null
                            }
                            return true
                        }

                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                    }
                }
            },
            update = { tv ->
                textureViewRef = tv
                onRegisterTextureView?.invoke(tv)
                applyTextureAspectTransform(tv, videoW, videoH, scaleMode)
            }
        )

        // Hold last real cached snapshot (or subtle dark scrim) until clean frame confirmed
        val snap = cachedSnapshot
        if (liveOverlayFadeAlpha > 0.01f) {
            if (snap != null) {
                Image(
                    bitmap = snap.asImageBitmap(),
                    contentDescription = "${camera.displayName} last cached snapshot",
                    contentScale = if (scaleMode == VideoScaleMode.FIT) ContentScale.Fit else ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = liveOverlayFadeAlpha * 0.78f }
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = liveOverlayFadeAlpha }
                        .background(
                            Brush.linearGradient(
                                colors = listOf(
                                    Color(0xFF0A0D12),
                                    Color(0xFF141922),
                                    Color(0xFF0A0D12)
                                )
                            )
                        )
                )
            }
        }

        // Subtle vignette only when overlay badges are shown
        if (showDecoderBadge) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.16f),
                                Color.Transparent,
                                Color.Black.copy(alpha = 0.45f)
                            )
                        )
                    )
            )
        }

        // Live HW/SW decoder pill top-left once frames start rendering
        if (showDecoderBadge && decoderState.isRendering) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(HudGlassDark)
                    .border(1.dp, HudGlassBorder, RoundedCornerShape(999.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text(
                    text = if (decoderState.isHwDecoder) "HW" else "SW",
                    color = if (decoderState.isHwDecoder) Color(0xFF6EE7B7) else Color(0xFFFCD34D),
                    fontFamily = MonoFontFamily,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "${"%.0f".format(decoderState.liveFps)} fps",
                    color = Color.White,
                    fontFamily = MonoFontFamily,
                    fontSize = 9.sp
                )
            }
        }

        // Honest live connection state placeholder until real MediaCodec frames render
        if (showStatusOverlay && !decoderState.isRendering) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (camera.connectionState) {
                    ConnectionState.RECONNECTING -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(26.dp),
                            strokeWidth = 2.5.dp,
                            color = Color(0xFFFCD34D)
                        )
                    }
                    ConnectionState.LIVE -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(26.dp),
                            strokeWidth = 2.5.dp,
                            color = Color(0xFF6EE7B7)
                        )
                    }
                    ConnectionState.OFFLINE -> {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(CircleShape)
                                .background(HudGlassDark)
                                .border(1.dp, HudGlassBorder, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.VideocamOff,
                                contentDescription = "Camera offline",
                                tint = Color.White.copy(alpha = 0.85f),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }

                Text(
                    text = when {
                        camera.connectionState == ConnectionState.LIVE && !decoderState.csd0Ready ->
                            "Waiting for HEVC VPS/SPS/PPS…"
                        camera.connectionState == ConnectionState.LIVE && !decoderState.idrSeen ->
                            "Waiting for IDR keyframe…"
                        else -> camera.statusDetail
                    },
                    color = Color.White.copy(alpha = 0.9f),
                    fontFamily = MonoFontFamily,
                    fontSize = 10.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 2
                )

                val err = camera.telemetry.lastError
                val mainMsg = when {
                    camera.connectionState == ConnectionState.LIVE && !decoderState.csd0Ready ->
                        "Waiting for HEVC VPS/SPS/PPS…"
                    camera.connectionState == ConnectionState.LIVE && !decoderState.idrSeen ->
                        "Waiting for IDR keyframe…"
                    else -> camera.statusDetail
                }
                val isDuplicateError = !err.isNullOrBlank() &&
                    (err.trim().equals(mainMsg.trim(), ignoreCase = true) ||
                        mainMsg.contains(err.trim(), ignoreCase = true) ||
                        err.trim().contains(mainMsg.trim(), ignoreCase = true))
                if (!err.isNullOrBlank() && !isDuplicateError && camera.connectionState == ConnectionState.OFFLINE) {
                    Text(
                        text = err.take(80),
                        color = Color(0xFFFCA5A5),
                        fontFamily = MonoFontFamily,
                        fontSize = 9.sp,
                        textAlign = TextAlign.Center,
                        maxLines = 2
                    )
                }

                if (onRetry != null && camera.connectionState == ConnectionState.OFFLINE) {
                    IconButton(
                        onClick = onRetry,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(HudGlassDark)
                            .border(1.dp, HudGlassBorder, CircleShape)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Retry connection",
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}
