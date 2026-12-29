package com.example.feature.timeline

import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.example.core.data.ClipDownloadState
import com.example.core.data.db.ClipLedgerEntity
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale

private val PLAYBACK_SPEEDS = listOf(1f, 2f, 4f, 16f)

@OptIn(UnstableApi::class)
@Composable
fun TimelineExoPlayerCard(
    activeClip: ClipLedgerEntity?,
    thumbnailPath: String?,
    downloadState: ClipDownloadState?,
    isFullscreen: Boolean,
    onToggleFullscreen: () -> Unit,
    onDownloadClip: (ClipLedgerEntity) -> Unit,
    onSnapshot: (ClipLedgerEntity, Long) -> Unit,
    onSaveClip: (ClipLedgerEntity) -> Unit,
    onRequestPip: () -> Unit,
    onPlaybackPositionSecChanged: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val colors = MiCamThemeTokens.colors
    var isPlaying by remember { mutableStateOf(false) }
    var isMuted by remember { mutableStateOf(false) }
    var speedIndex by remember { mutableStateOf(0) }
    var currentPosMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    val speed = PLAYBACK_SPEEDS[speedIndex]

    val localMp4File = remember(activeClip?.localPath) {
        activeClip?.localPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
    }

    val exoPlayer = remember(context) {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                durationMs = exoPlayer.duration.coerceAtLeast(0L)
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    LaunchedEffect(localMp4File?.absolutePath) {
        if (localMp4File != null) {
            exoPlayer.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(localMp4File)))
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
            exoPlayer.volume = if (isMuted) 0f else 1f
            exoPlayer.playbackParameters = PlaybackParameters(speed)
        } else {
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
            currentPosMs = 0L
            durationMs = 0L
        }
    }

    LaunchedEffect(isMuted) {
        exoPlayer.volume = if (isMuted) 0f else 1f
    }

    LaunchedEffect(speed) {
        exoPlayer.playbackParameters = PlaybackParameters(speed)
    }

    LaunchedEffect(localMp4File, activeClip?.rdtStartSec, isPlaying) {
        while (localMp4File != null) {
            val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
            currentPosMs = pos
            durationMs = exoPlayer.duration.coerceAtLeast(0L)
            if (isPlaying && activeClip != null && activeClip.rdtStartSec > 0L) {
                val epochSec = activeClip.rdtStartSec + (pos / 1000L)
                onPlaybackPositionSecChanged(TimelineFormatters.secondOfDayFromEpochSec(epochSec))
            }
            delay(250L)
        }
    }

    val cardShape = RoundedCornerShape(if (isFullscreen) 0.dp else 20.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(Color.Black)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clickable {
                    if (localMp4File != null) {
                        if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                    } else if (activeClip != null && downloadState?.inProgress != true) {
                        onDownloadClip(activeClip)
                    }
                }
                .testTag("timeline_player_viewport")
        ) {
            if (localMp4File != null) {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            useController = false
                            player = exoPlayer
                        }
                    },
                    update = { pv -> pv.player = exoPlayer },
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                if (!thumbnailPath.isNullOrBlank()) {
                    AsyncImage(
                        model = File(thumbnailPath),
                        contentDescription = activeClip?.timeLabel ?: "Clip preview",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.45f)),
                    contentAlignment = Alignment.Center
                ) {
                    when {
                        downloadState?.inProgress == true -> {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(contentAlignment = Alignment.Center) {
                                    if (downloadState.totalBytes > 0L) {
                                        CircularProgressIndicator(
                                            progress = { downloadState.progress },
                                            color = Color.White,
                                            trackColor = Color.White.copy(alpha = 0.25f),
                                            strokeWidth = 3.dp,
                                            modifier = Modifier.size(54.dp)
                                        )
                                    } else {
                                        CircularProgressIndicator(
                                            color = Color.White,
                                            strokeWidth = 3.dp,
                                            modifier = Modifier.size(54.dp)
                                        )
                                    }
                                    Text(
                                        text = if (downloadState.totalBytes > 0L) "${(downloadState.progress * 100).toInt()}%" else "RDT1",
                                        color = Color.White,
                                        fontFamily = MonoFontFamily,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                Text(
                                    text = "Pulling MP4 • ${"%.1f".format(Locale.US, downloadState.bytesWritten / (1024f * 1024f))} MB",
                                    color = Color.White,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 11.sp
                                )
                            }
                        }
                        activeClip != null -> {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(
                                    modifier = Modifier
                                        .size(54.dp)
                                        .clip(CircleShape)
                                        .background(Color.White.copy(alpha = 0.18f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Download,
                                        contentDescription = "Download clip for playback",
                                        tint = Color.White,
                                        modifier = Modifier.size(28.dp)
                                    )
                                }
                                Text(
                                    text = "Tap to pull ${activeClip.timeLabel} via RDT 1",
                                    color = Color.White,
                                    fontFamily = SansFontFamily,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                        else -> {
                            Text(
                                text = "Select a clip or tap Sync SD",
                                color = Color.White.copy(alpha = 0.8f),
                                fontFamily = SansFontFamily,
                                fontSize = 13.sp
                            )
                        }
                    }
                }
            }

            // Top gradient overlay: Clip badge & Codec tag
            if (activeClip != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Black.copy(alpha = 0.65f), Color.Transparent)
                            )
                        )
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${activeClip.cameraName} • ${activeClip.timeLabel}",
                        color = Color.White,
                        fontFamily = MonoFontFamily,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                    val tag = when {
                        localMp4File != null -> activeClip.codecTag?.uppercase(Locale.US) ?: "LOCAL MP4"
                        !activeClip.telegramMessageId?.toString().isNullOrBlank() -> "TELEGRAM"
                        else -> "SD CARD"
                    }
                    Text(
                        text = tag,
                        color = Color.White,
                        fontFamily = MonoFontFamily,
                        fontSize = 10.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color.White.copy(alpha = 0.18f))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }

            // Bottom subtle playback progress line
            if (localMp4File != null && durationMs > 0L) {
                val frac = (currentPosMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .align(Alignment.BottomCenter)
                        .background(Color.White.copy(alpha = 0.2f))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(frac)
                            .height(3.dp)
                            .background(colors.emerald)
                    )
                }
            }
        }

        // Player control strip (all touch targets >= 48dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF141416))
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = {
                        if (localMp4File != null) {
                            if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                        } else if (activeClip != null && downloadState?.inProgress != true) {
                            onDownloadClip(activeClip)
                        }
                    },
                    modifier = Modifier.testTag("timeline_play_pause_btn")
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = if (isPlaying) "Pause playback" else "Play clip",
                        tint = Color.White
                    )
                }
                IconButton(
                    onClick = { isMuted = !isMuted },
                    modifier = Modifier.testTag("timeline_mute_btn")
                ) {
                    Icon(
                        imageVector = if (isMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                        contentDescription = if (isMuted) "Unmute" else "Mute",
                        tint = Color.White
                    )
                }
                // Speed Pill (1x / 2x / 4x / 16x)
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { speedIndex = (speedIndex + 1) % PLAYBACK_SPEEDS.size }
                        .padding(horizontal = 10.dp, vertical = 14.dp)
                        .testTag("timeline_speed_pill"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "${speed.toInt()}x",
                        color = if (speed > 1f) colors.amber else Color.White,
                        fontFamily = MonoFontFamily,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = { if (activeClip != null) onSnapshot(activeClip, currentPosMs) },
                    enabled = localMp4File != null,
                    modifier = Modifier.testTag("timeline_snapshot_btn")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PhotoCamera,
                        contentDescription = "Save snapshot",
                        tint = if (localMp4File != null) Color.White else Color.White.copy(alpha = 0.35f),
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(
                    onClick = { if (activeClip != null) onSaveClip(activeClip) },
                    enabled = localMp4File != null,
                    modifier = Modifier.testTag("timeline_save_clip_btn")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SaveAlt,
                        contentDescription = "Save clip to phone",
                        tint = if (localMp4File != null) Color.White else Color.White.copy(alpha = 0.35f),
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(
                    onClick = onRequestPip,
                    modifier = Modifier.testTag("timeline_pip_btn")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PictureInPictureAlt,
                        contentDescription = "Picture in picture",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(
                    onClick = onToggleFullscreen,
                    modifier = Modifier.testTag("timeline_fullscreen_btn")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Fullscreen,
                        contentDescription = "Toggle fullscreen",
                        tint = Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }
    }
}
