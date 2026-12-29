package com.example.feature.timeline

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.core.data.ClipDownloadState
import com.example.core.data.db.ClipLedgerEntity
import com.example.core.data.db.MissingGapEntity
import com.example.core.protocol.RdtProtocol
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.getValue
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily
import com.example.ui.theme.WarmBlueAccent
import java.io.File

@Composable
fun TimelineGalleryHeader(
    sourceTab: TimelineSourceTab,
    selectedHour: Int?,
    selectedClipIds: Set<String>,
    onSelectSourceTab: (TimelineSourceTab) -> Unit,
    onBackToHours: () -> Unit,
    onClearSelection: () -> Unit,
    onSaveSelectedToPhone: () -> Unit,
    onClearSelectedCache: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (selectedHour != null && selectedClipIds.isEmpty()) {
                    IconButton(onClick = onBackToHours, modifier = Modifier.testTag("gallery_back_to_hours_btn")) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back to hourly grid", tint = colors.textPrimary)
                    }
                }
                Text(
                    text = when {
                        selectedClipIds.isNotEmpty() -> "${selectedClipIds.size} selected"
                        selectedHour != null -> String.format("%02d:00 – %02d:59", selectedHour, selectedHour)
                        else -> "All playback videos"
                    },
                    color = colors.textPrimary,
                    fontFamily = SansFontFamily,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            if (selectedClipIds.isNotEmpty()) {
                IconButton(onClick = onClearSelection) {
                    Icon(Icons.Rounded.Close, contentDescription = "Clear selection", tint = colors.textSecondary)
                }
            }
        }

        // Source Tabs (Local | microSD card) with sliding spring pill
        val trackShape = RoundedCornerShape(12.dp)
        val tabShape = RoundedCornerShape(9.dp)
        val tabs = TimelineSourceTab.entries
        val activeIndex = tabs.indexOf(sourceTab).coerceAtLeast(0)
        val gap = 4.dp

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .clip(trackShape)
                .background(colors.surfaceSubtle)
                .border(1.dp, colors.hairline, trackShape)
                .padding(4.dp)
        ) {
            val segmentWidth = (maxWidth - gap * (tabs.size - 1)) / tabs.size
            val indicatorOffset by animateDpAsState(
                targetValue = (segmentWidth + gap) * activeIndex,
                animationSpec = spring(dampingRatio = 0.85f, stiffness = 520f),
                label = "gallery_source_pill_offset"
            )

            Box(
                modifier = Modifier
                    .offset(x = indicatorOffset)
                    .width(segmentWidth)
                    .height(44.dp)
                    .clip(tabShape)
                    .background(colors.accentPrimary)
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(gap)
            ) {
                tabs.forEach { tab ->
                    val active = tab == sourceTab
                    val fgColor by animateColorAsState(
                        targetValue = if (active) colors.onAccentPrimary else colors.textSecondary,
                        animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing),
                        label = "gallery_source_fg"
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                            .clip(tabShape)
                            .clickable { onSelectSourceTab(tab) }
                            .testTag("gallery_source_${tab.name.lowercase()}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = tab.label,
                            color = fgColor,
                            fontFamily = SansFontFamily,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // Multi-Select Action Bar
        if (selectedClipIds.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surface)
                    .border(1.dp, colors.hairlineStrong, RoundedCornerShape(12.dp))
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                MultiActionChip(Icons.Rounded.SaveAlt, "Save", colors.emerald, onSaveSelectedToPhone)
                MultiActionChip(Icons.Rounded.DeleteOutline, "Clear Cache", colors.crimson, onClearSelectedCache)
            }
        }
    }
}

@Composable
private fun MultiActionChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(16.dp))
        Text(label, color = tint, fontFamily = SansFontFamily, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun GalleryHourlyBucketTile(
    bucket: HourlyBucket,
    thumbnailPath: String?,
    onRequestThumb: (ClipLedgerEntity) -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MiCamThemeTokens.colors
    LaunchedEffect(bucket.representativeClip?.id, thumbnailPath) {
        if (thumbnailPath.isNullOrBlank()) {
            bucket.representativeClip?.let(onRequestThumb)
        }
    }

    val tileShape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .aspectRatio(1f)
            .clip(tileShape)
            .background(colors.surfaceSubtle)
            .border(1.dp, colors.hairline, tileShape)
            .clickable(onClick = onClick)
            .testTag("gallery_hour_${bucket.hour}")
    ) {
        if (!thumbnailPath.isNullOrBlank()) {
            AsyncImage(
                model = File(thumbnailPath),
                contentDescription = "Hour ${bucket.label}",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.VideoLibrary,
                    contentDescription = null,
                    tint = colors.textTertiary.copy(alpha = 0.55f),
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        // Bottom scrim + hour label + count
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f)))
                )
                .padding(horizontal = 6.dp, vertical = 5.dp)
        ) {
            Text(
                text = bucket.label,
                color = Color.White,
                fontFamily = MonoFontFamily,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "${bucket.clips.size} clips",
                color = Color.White.copy(alpha = 0.85f),
                fontFamily = SansFontFamily,
                fontSize = 9.sp
            )
        }

        // Power cut badge
        if (bucket.gapCount > 0) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.amber.copy(alpha = 0.92f))
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Icon(Icons.Rounded.FlashOff, contentDescription = "Power cut gap", tint = Color.Black, modifier = Modifier.size(10.dp))
                Text("${bucket.gapCount}", color = Color.Black, fontFamily = MonoFontFamily, fontSize = 9.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GalleryClipTile(
    clip: ClipLedgerEntity,
    thumbnailPath: String?,
    downloadState: ClipDownloadState?,
    isSelected: Boolean,
    inMultiSelect: Boolean,
    isActive: Boolean,
    onRequestThumb: (ClipLedgerEntity) -> Unit,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MiCamThemeTokens.colors
    val isLocal = !clip.localPath.isNullOrBlank() && File(clip.localPath).exists()

    LaunchedEffect(clip.id, thumbnailPath) {
        if (thumbnailPath.isNullOrBlank()) onRequestThumb(clip)
    }

    Box(
        modifier = modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surfaceSubtle)
            .border(
                width = if (isSelected || isActive) 2.dp else 1.dp,
                color = when {
                    isSelected -> WarmBlueAccent
                    isActive -> colors.emerald
                    else -> colors.hairline
                },
                shape = RoundedCornerShape(12.dp)
            )
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongPress
            )
            .testTag("gallery_clip_${clip.rdtStartSec}")
    ) {
        if (!thumbnailPath.isNullOrBlank()) {
            AsyncImage(
                model = File(thumbnailPath),
                contentDescription = clip.timeLabel,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = RdtProtocol.formatIstHourMinute(clip.rdtStartSec),
                    color = colors.textTertiary,
                    fontFamily = MonoFontFamily,
                    fontSize = 10.sp
                )
            }
        }

        if (downloadState?.inProgress == true) {
            Box(
                modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    progress = { if (downloadState.totalBytes > 0L) downloadState.progress else 0.25f },
                    color = Color.White,
                    strokeWidth = 2.5.dp,
                    modifier = Modifier.size(28.dp)
                )
            }
        }

        // Top badges
        Row(
            modifier = Modifier.fillMaxWidth().align(Alignment.TopCenter).padding(4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (inMultiSelect) {
                Icon(
                    imageVector = if (isSelected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                    contentDescription = if (isSelected) "Selected" else "Not selected",
                    tint = if (isSelected) WarmBlueAccent else Color.White,
                    modifier = Modifier.size(18.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.35f))
                )
            } else {
                Spacer(Modifier.width(1.dp))
            }
            if (isLocal) {
                Icon(
                    imageVector = Icons.Rounded.DownloadDone,
                    contentDescription = "Cached locally",
                    tint = colors.emerald,
                    modifier = Modifier.size(15.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.6f)).padding(2.dp)
                )
            }
        }

        // Bottom time & duration/size
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.8f))))
                .padding(horizontal = 5.dp, vertical = 4.dp)
        ) {
            Text(
                text = clip.timeLabel,
                color = Color.White,
                fontFamily = MonoFontFamily,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
            Text(
                text = TimelineFormatters.formatClipSubtitle(clip),
                color = Color.White.copy(alpha = 0.8f),
                fontFamily = MonoFontFamily,
                fontSize = 8.sp,
                maxLines = 1
            )
        }
    }
}

@Composable
fun GalleryMissingGapTile(
    gap: MissingGapEntity,
    modifier: Modifier = Modifier
) {
    val colors = MiCamThemeTokens.colors
    Column(
        modifier = modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.amberContainer)
            .border(1.dp, colors.amber.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
            .padding(6.dp)
            .testTag("gallery_gap_${gap.id}"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Rounded.FlashOff,
            contentDescription = "Missing footage gap",
            tint = colors.amber,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "MISSING",
            color = colors.amber,
            fontFamily = MonoFontFamily,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = TimelineFormatters.formatGapRangeLabel(gap),
            color = colors.textSecondary,
            fontFamily = MonoFontFamily,
            fontSize = 8.sp,
            textAlign = TextAlign.Center,
            lineHeight = 10.sp
        )
    }
}
