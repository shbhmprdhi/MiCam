package com.example.feature.surveillance

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Timeline
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.core.data.db.SurveillanceEventEntity
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.formatTitleCaseCameraName
import com.example.ui.components.HairlineCard
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily
import java.io.File

enum class EventFilterChip(val label: String) {
    ALL("All"),
    PERSON("Person"),
    PETS("Pets"),
    VEHICLES("Vehicles"),
    MOTION("Motion"),
    CROSS_CAM("Cross-Cam")
}

@Composable
fun SurveillanceEventsContent(
    events: List<SurveillanceEventEntity>,
    cameras: List<CameraDeviceState>,
    showBoxes: Boolean,
    isGeminiBusy: Boolean,
    onToggleShowBoxes: (Boolean) -> Unit,
    onAskAiVideo: (SurveillanceEventEntity) -> Unit,
    onOpenInTimeline: (cameraDid: String) -> Unit,
    onDeleteEvent: (SurveillanceEventEntity) -> Unit
) {
    val colors = MiCamThemeTokens.colors
    var filter by remember { mutableStateOf(EventFilterChip.ALL) }

    val filtered = remember(events, filter) {
        events.filter { ev ->
            when (filter) {
                EventFilterChip.ALL -> true
                EventFilterChip.PERSON -> ev.label.equals("person", ignoreCase = true)
                EventFilterChip.PETS -> CocoCategory.categoryForLabel(ev.label) == CocoCategory.PETS
                EventFilterChip.VEHICLES -> CocoCategory.categoryForLabel(ev.label) == CocoCategory.VEHICLES
                EventFilterChip.MOTION -> ev.kind == SurveillanceKind.MOTION.name
                EventFilterChip.CROSS_CAM -> ev.kind == SurveillanceKind.CROSS_CAM.name
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Controls row: filter chips + Show Boxes switch
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                EventFilterChip.entries.forEach { chip ->
                    val active = chip == filter
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (active) colors.accentPrimary else colors.surface)
                            .border(1.dp, if (active) Color.Transparent else colors.hairline, RoundedCornerShape(999.dp))
                            .clickable { filter = chip }
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                            .testTag("watch_filter_${chip.name.lowercase()}")
                    ) {
                        Text(
                            text = chip.label,
                            color = if (active) colors.onAccentPrimary else colors.textSecondary,
                            fontFamily = SansFontFamily,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        // Show Boxes toggle bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(colors.surface)
                .border(1.dp, colors.hairline, RoundedCornerShape(14.dp))
                .padding(horizontal = 14.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = if (showBoxes) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
                    contentDescription = null,
                    tint = colors.textSecondary,
                    modifier = Modifier.size(18.dp)
                )
                Column {
                    Text(
                        text = "Show Boxes & Coordinates",
                        color = colors.textPrimary,
                        fontFamily = SansFontFamily,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Snapshots stay unmarked on disk",
                        color = colors.textTertiary,
                        fontFamily = MonoFontFamily,
                        fontSize = 10.sp
                    )
                }
            }
            Switch(
                checked = showBoxes,
                onCheckedChange = onToggleShowBoxes,
                modifier = Modifier.testTag("watch_show_boxes_switch")
            )
        }

        if (filtered.isEmpty()) {
            HairlineCard(modifier = Modifier.fillMaxWidth(), shapeRadiusDp = 18) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "No surveillance events yet",
                        color = colors.textPrimary,
                        fontFamily = SansFontFamily,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Tap Start Watch above to detect motion, people, pets, and vehicles locally on 360p feeds.",
                        color = colors.textSecondary,
                        fontFamily = SansFontFamily,
                        fontSize = 12.sp
                    )
                }
            }
        } else {
            filtered.forEach { ev ->
                androidx.compose.runtime.key(ev.id) {
                    val camName = remember(cameras, ev.cameraDid) {
                        cameras.firstOrNull { it.did == ev.cameraDid || it.id == ev.cameraDid }
                            ?.let { formatTitleCaseCameraName(it.displayName) }
                            ?: formatTitleCaseCameraName(ev.cameraDid)
                    }
                    val onAsk = remember(ev.id, onAskAiVideo) { { onAskAiVideo(ev) } }
                    val onOpen = remember(ev.cameraDid, onOpenInTimeline) { { onOpenInTimeline(ev.cameraDid) } }
                    val onDel = remember(ev.id, onDeleteEvent) { { onDeleteEvent(ev) } }
                    SurveillanceEventCard(
                        event = ev,
                        cameraName = camName,
                        showBoxes = showBoxes,
                        isGeminiBusy = isGeminiBusy,
                        onAskAiVideo = onAsk,
                        onOpenInTimeline = onOpen,
                        onDelete = onDel
                    )
                }
            }
        }
    }
}

@Composable
private fun SurveillanceEventCard(
    event: SurveillanceEventEntity,
    cameraName: String,
    showBoxes: Boolean,
    isGeminiBusy: Boolean,
    onAskAiVideo: () -> Unit,
    onOpenInTimeline: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    val bbox = remember(event.bboxNormJson) { ZoneAndCoordMapper.decodeBoxJson(event.bboxNormJson) }
    val caption = remember(event, cameraName, bbox) {
        if (event.kind == SurveillanceKind.CROSS_CAM.name) {
            "Cross-Cam · ${event.label} · ${ZoneAndCoordMapper.formatTimeIst(event.timestampMs)}"
        } else {
            ZoneAndCoordMapper.formatPinpointCaption(
                cameraName = cameraName,
                label = event.label,
                confidence = event.confidence,
                zoneName = event.zoneName,
                box = bbox,
                timestampMs = event.timestampMs
            )
        }
    }
    val boxColor = eventBadgeColor(event)
    val snapFile = remember(event.snapshotPath) { event.snapshotPath.takeIf { it.isNotBlank() }?.let { File(it) } }
    val snapExists by produceState(initialValue = false, snapFile) {
        value = if (snapFile == null) false else withContext(Dispatchers.IO) { snapFile.exists() }
    }

    HairlineCard(modifier = Modifier.fillMaxWidth(), shapeRadiusDp = 18) {
        Column {
            if (snapFile != null && snapExists) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .background(Color.Black)
                ) {
                    AsyncImage(
                        model = snapFile,
                        contentDescription = caption,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                    if (showBoxes && bbox != null) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val left = bbox.x1 * size.width
                            val top = bbox.y1 * size.height
                            val w = (bbox.width * size.width).coerceAtLeast(8f)
                            val h = (bbox.height * size.height).coerceAtLeast(8f)
                            drawRect(
                                color = boxColor,
                                topLeft = Offset(left, top),
                                size = Size(w, h),
                                style = Stroke(width = 4f)
                            )
                            drawCircle(
                                color = boxColor,
                                radius = 5f,
                                center = Offset(bbox.cx * size.width, bbox.cy * size.height)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(8.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color.Black.copy(alpha = 0.72f))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = "${event.label.uppercase()} ${(event.confidence * 100).toInt()}% • ${event.zoneName}",
                                color = boxColor,
                                fontFamily = MonoFontFamily,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    if (event.aiSuspicious || event.kind == SurveillanceKind.CROSS_CAM.name) {
                        Row(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(8.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFFD92D20).copy(alpha = 0.9f))
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = if (event.kind == SurveillanceKind.CROSS_CAM.name) Icons.Rounded.Link else Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(12.dp)
                            )
                            Text(
                                text = if (event.kind == SurveillanceKind.CROSS_CAM.name) "CROSS-CAM" else "REVIEW",
                                color = Color.White,
                                fontFamily = MonoFontFamily,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }

            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = caption,
                    color = colors.textPrimary,
                    fontFamily = MonoFontFamily,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
                if (!event.aiTag.isNullOrBlank() || !event.aiNote.isNullOrBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.surfaceSubtle)
                            .border(1.dp, colors.hairline, RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = colors.warmGold,
                            modifier = Modifier.size(15.dp)
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (!event.aiTag.isNullOrBlank()) {
                                Text(
                                    text = "${event.aiTag}${event.aiAction?.let { " · $it" }.orEmpty()}",
                                    color = colors.textPrimary,
                                    fontFamily = SansFontFamily,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            if (!event.aiNote.isNullOrBlank()) {
                                Text(
                                    text = event.aiNote,
                                    color = colors.textSecondary,
                                    fontFamily = SansFontFamily,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(colors.surfaceSubtle)
                                .border(1.dp, colors.hairline, RoundedCornerShape(999.dp))
                                .clickable(enabled = !isGeminiBusy, onClick = onAskAiVideo)
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                                .testTag("watch_ask_ai_video_${event.id}"),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = colors.warmGold, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = "Ask AI Video",
                                color = colors.textPrimary,
                                fontFamily = SansFontFamily,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(colors.surfaceSubtle)
                                .border(1.dp, colors.hairline, RoundedCornerShape(999.dp))
                                .clickable(onClick = onOpenInTimeline)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.Timeline, contentDescription = null, tint = colors.textSecondary, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = "Timeline",
                                color = colors.textPrimary,
                                fontFamily = SansFontFamily,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    IconButton(onClick = onDelete) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = "Delete surveillance event",
                            tint = colors.textTertiary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

fun eventBadgeColor(event: SurveillanceEventEntity): Color = when {
    event.aiSuspicious || event.kind == SurveillanceKind.CROSS_CAM.name -> Color(0xFFEF4444)
    event.label.equals("person", ignoreCase = true) -> Color(0xFF3B82F6)
    CocoCategory.categoryForLabel(event.label) == CocoCategory.PETS -> Color(0xFF22C55E)
    CocoCategory.categoryForLabel(event.label) == CocoCategory.VEHICLES -> Color(0xFFF59E0B)
    else -> Color(0xFFF97316)
}
