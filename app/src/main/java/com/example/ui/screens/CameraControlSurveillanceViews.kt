package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Timeline
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.example.core.data.db.SurveillanceEventEntity
import com.example.core.data.db.SurveillanceSummaryEntity
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.formatTitleCaseCameraName
import com.example.feature.surveillance.CocoCategory
import com.example.feature.surveillance.DetectionModelCatalog
import com.example.feature.surveillance.GeminiQuotaGuard
import com.example.feature.surveillance.LiveOverlayState
import com.example.feature.surveillance.RedFlagFinding
import com.example.feature.surveillance.SurveillanceKind
import com.example.feature.surveillance.SurveillanceModelState
import com.example.feature.surveillance.SurveillanceModelStatus
import com.example.feature.surveillance.SurveillanceQaMessage
import com.example.feature.surveillance.VerboseDecisionEntry
import com.example.feature.surveillance.VerboseDecisionLevel
import com.example.feature.surveillance.ZoneAndCoordMapper
import com.example.feature.surveillance.eventBadgeColor
import com.example.ui.components.HairlineCard
import com.example.ui.components.VideoScaleMode
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily
import com.example.ui.theme.WarmBlueAccent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

private val PersonBlue = Color(0xFF3B82F6)
private val PetGreen = Color(0xFF22C55E)
private val VehicleAmber = Color(0xFFF59E0B)
private val MotionOrange = Color(0xFFF97316)
private val AlertRed = Color(0xFFEF4444)

/**
 * Pure leaf Canvas overlay reading `liveOverlays` strictly inside its own scope so moving
 * bounding boxes NEVER recompose the sticky header, PTZ ring, tabs, or chat list.
 *
 * Maps normalized `(0.0..1.0)` coordinates strictly to the rendered video rect for
 * `ContentScale.Fit` (accounting for letterboxing/pillarboxing on 360p & 2K) or `FILL`.
 */
@Composable
fun LiveDetectionOverlayCanvas(
    cameraId: String,
    videoWidth: Int,
    videoHeight: Int,
    scaleMode: VideoScaleMode,
    showBoxes: Boolean,
    verboseEnabled: Boolean,
    liveOverlaysFlow: StateFlow<Map<String, LiveOverlayState>>,
    modifier: Modifier = Modifier
) {
    val overlays by liveOverlaysFlow.collectAsStateWithLifecycle()
    val overlay = overlays[cameraId]
    if (!showBoxes && !verboseEnabled) return

    val textMeasurer: TextMeasurer = rememberTextMeasurer()
    val pulseActive = overlay?.let { it.loiteringActive || it.crossCamActive } == true
    val pulseAlpha = if (pulseActive) {
        val inf = rememberInfiniteTransition(label = "alert_box_pulse")
        val a by inf.animateFloat(
            initialValue = 0.45f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(500, easing = LinearEasing), RepeatMode.Reverse),
            label = "alert_pulse_alpha"
        )
        a
    } else 1f

    val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(10f, 7f), 0f) }
    val tagStyle = remember {
        TextStyle(
            fontFamily = MonoFontFamily,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White,
            fontFeatureSettings = "tnum"
        )
    }

    Box(modifier = modifier) {
        if (showBoxes && overlay != null) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val rect = computeRenderedVideoRect(
                    canvasW = size.width,
                    canvasH = size.height,
                    videoW = videoWidth,
                    videoH = videoHeight,
                    scaleMode = scaleMode
                )

                // Draw tight clustered motion boxes (orange dashed + centroid dot)
                for (i in overlay.motionBoxes.indices) {
                    val mBox = overlay.motionBoxes[i]
                    val left = rect.left + mBox.x1 * rect.width
                    val top = rect.top + mBox.y1 * rect.height
                    val w = (mBox.width * rect.width).coerceAtLeast(10f)
                    val h = (mBox.height * rect.height).coerceAtLeast(10f)
                    drawRoundRect(
                        color = MotionOrange.copy(alpha = 0.9f),
                        topLeft = Offset(left, top),
                        size = Size(w, h),
                        cornerRadius = CornerRadius(8f, 8f),
                        style = Stroke(width = 3f, pathEffect = dashEffect)
                    )
                    overlay.motionCentroids.getOrNull(i)?.let { c ->
                        drawCircle(
                            color = MotionOrange,
                            radius = 5f,
                            center = Offset(rect.left + c.x * rect.width, rect.top + c.y * rect.height)
                        )
                    }
                }

                // Draw semantic object detections with rounded boxes + pill tags
                for (det in overlay.detections) {
                    val isAlert = overlay.loiteringActive || overlay.crossCamActive
                    val color = when {
                        isAlert -> AlertRed.copy(alpha = pulseAlpha)
                        det.label.equals("person", ignoreCase = true) -> PersonBlue
                        det.category == CocoCategory.PETS -> PetGreen
                        det.category == CocoCategory.VEHICLES -> VehicleAmber
                        else -> MotionOrange
                    }
                    val left = rect.left + det.bbox.x1 * rect.width
                    val top = rect.top + det.bbox.y1 * rect.height
                    val w = (det.bbox.width * rect.width).coerceAtLeast(12f)
                    val h = (det.bbox.height * rect.height).coerceAtLeast(12f)

                    drawRoundRect(
                        color = color,
                        topLeft = Offset(left, top),
                        size = Size(w, h),
                        cornerRadius = CornerRadius(10f, 10f),
                        style = Stroke(width = if (isAlert) 5f else 4f)
                    )

                    val zone = ZoneAndCoordMapper.zoneNameForBox(det.bbox)
                    val tagText = "${det.label} ${(det.confidence * 100).toInt()}% · $zone"
                    val measured = textMeasurer.measure(tagText, style = tagStyle)
                    val pillW = measured.size.width + 14f
                    val pillH = measured.size.height + 6f
                    val pillX = left.coerceIn(4f, (size.width - pillW - 4f).coerceAtLeast(4f))
                    val pillY = (top - pillH - 3f).let { if (it < 4f) top + 4f else it }

                    drawRoundRect(
                        color = color.copy(alpha = 0.90f),
                        topLeft = Offset(pillX, pillY),
                        size = Size(pillW, pillH),
                        cornerRadius = CornerRadius(8f, 8f)
                    )
                    drawText(
                        textLayoutResult = measured,
                        topLeft = Offset(pillX + 7f, pillY + 3f)
                    )
                }
            }
        }

        // Bottom-left Verbose corner HUD strip (strictly gated by Verbose toggle)
        if (verboseEnabled) {
            val hudText = overlay?.verboseHudLine?.takeIf { it.isNotBlank() }
                ?: "AI idle · waiting for frame…"
            Text(
                text = hudText,
                color = Color(0xFFE6EDF3),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    fontFamily = MonoFontFamily,
                    fontSize = 9.sp,
                    fontFeatureSettings = "tnum"
                ),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.68f))
                    .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 7.dp, vertical = 3.dp)
                    .testTag("viewport_verbose_hud_strip")
            )
        }
    }
}

private data class VideoRect(val left: Float, val top: Float, val width: Float, val height: Float)

private fun computeRenderedVideoRect(
    canvasW: Float,
    canvasH: Float,
    videoW: Int,
    videoH: Int,
    scaleMode: VideoScaleMode
): VideoRect {
    if (canvasW <= 0f || canvasH <= 0f || videoW <= 0 || videoH <= 0) {
        return VideoRect(0f, 0f, canvasW, canvasH)
    }
    val videoAspect = videoW.toFloat() / videoH.toFloat()
    val viewAspect = canvasW / canvasH
    return if (scaleMode == VideoScaleMode.FIT) {
        if (videoAspect > viewAspect) {
            val h = canvasW / videoAspect
            VideoRect(0f, (canvasH - h) * 0.5f, canvasW, h)
        } else {
            val w = canvasH * videoAspect
            VideoRect((canvasW - w) * 0.5f, 0f, w, canvasH)
        }
    } else {
        // FILL center-crops
        if (videoAspect > viewAspect) {
            val w = canvasH * videoAspect
            VideoRect((canvasW - w) * 0.5f, 0f, w, canvasH)
        } else {
            val h = canvasW / videoAspect
            VideoRect(0f, (canvasH - h) * 0.5f, canvasW, h)
        }
    }
}

enum class DetectFilterChip(val label: String) {
    ALL("All"),
    PERSON("Person"),
    PETS("Pets"),
    VEHICLES("Vehicles"),
    BAGS("Bags"),
    MOTION("Motion"),
    CROSS_CAM("Cross-Cam")
}

@Composable
fun CameraDetectTabContent(
    camera: CameraDeviceState,
    allCameras: List<CameraDeviceState>,
    bothCamerasScope: Boolean,
    onSetScopeBoth: (Boolean) -> Unit,
    showBoxes: Boolean,
    onToggleShowBoxes: (Boolean) -> Unit,
    verboseEnabled: Boolean,
    onToggleVerbose: (Boolean) -> Unit,
    onOpenNightDim: () -> Unit,
    modelStatus: SurveillanceModelStatus,
    onSelectModel: (String) -> Unit,
    onDownloadModel: (String) -> Unit,
    liveOverlaysFlow: StateFlow<Map<String, LiveOverlayState>>,
    verboseLogsFlow: StateFlow<List<VerboseDecisionEntry>>,
    onClearVerboseLogs: () -> Unit,
    events: List<SurveillanceEventEntity>,
    isGeminiBusy: Boolean,
    feedbackMessage: String?,
    onDismissFeedback: () -> Unit,
    onAskAiVideo: (SurveillanceEventEntity) -> Unit,
    onOpenInTimeline: (String) -> Unit,
    onDeleteEvent: (SurveillanceEventEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MiCamThemeTokens.colors
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var filter by remember { mutableStateOf(DetectFilterChip.ALL) }
    var verboseExpanded by remember { mutableStateOf(true) }

    val filteredEvents = remember(events, filter, bothCamerasScope, camera.id, camera.did) {
        events.filter { ev ->
            val scopeOk = bothCamerasScope ||
                ev.cameraDid.equals(camera.did, ignoreCase = true) ||
                ev.cameraDid.equals(camera.id, ignoreCase = true)
            if (!scopeOk) return@filter false
            when (filter) {
                DetectFilterChip.ALL -> true
                DetectFilterChip.PERSON -> ev.label.equals("person", ignoreCase = true)
                DetectFilterChip.PETS -> CocoCategory.categoryForLabel(ev.label) == CocoCategory.PETS
                DetectFilterChip.VEHICLES -> CocoCategory.categoryForLabel(ev.label) == CocoCategory.VEHICLES
                DetectFilterChip.BAGS -> CocoCategory.categoryForLabel(ev.label) == CocoCategory.BAGS
                DetectFilterChip.MOTION -> ev.kind == SurveillanceKind.MOTION.name
                DetectFilterChip.CROSS_CAM -> ev.kind == SurveillanceKind.CROSS_CAM.name
            }
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 28.dp + navBarBottom),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (!feedbackMessage.isNullOrBlank()) {
            item(key = "detect_feedback") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.emeraldContainer)
                        .border(1.dp, colors.emerald.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
                        .clickable(onClick = onDismissFeedback)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(feedbackMessage, color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 11.sp, modifier = Modifier.weight(1f))
                    Text("OK", color = colors.emerald, fontFamily = MonoFontFamily, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        // Multi-model object detector selector & download card (always visible so users can upgrade)
        item(key = "model_banner") {
            DetectionModelSelectorCard(
                modelStatus = modelStatus,
                onSelectModel = onSelectModel,
                onDownloadModel = onDownloadModel
            )
        }

        // Compact control row: Watch Mode (This Cam / Both Cams), Show Boxes, Verbose, Night-Watch Dim
        item(key = "detect_controls") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ScopeSegmentPill(
                    bothSelected = bothCamerasScope,
                    onSelect = onSetScopeBoth
                )
                CompactToggleChip(label = "Boxes", active = showBoxes, onClick = { onToggleShowBoxes(!showBoxes) }, tag = "detect_boxes_toggle")
                CompactToggleChip(label = "Verbose", active = verboseEnabled, onClick = { onToggleVerbose(!verboseEnabled) }, tag = "detect_verbose_toggle")
                Box(
                    modifier = Modifier
                        .height(48.dp)
                        .clickable(onClick = onOpenNightDim)
                        .testTag("detect_night_dim_btn"),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(colors.surface)
                            .border(1.dp, colors.hairlineStrong, RoundedCornerShape(999.dp))
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(Icons.Rounded.Bedtime, contentDescription = "Night-Watch Dim", tint = colors.textPrimary, modifier = Modifier.size(13.dp))
                        Text("Dim", color = colors.textPrimary, fontFamily = MonoFontFamily, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        // Real-Time Live Detection Now Table (leaf reader of liveOverlaysFlow)
        item(key = "detect_live_table") {
            LiveDetectionNowCard(cameraId = camera.id, liveOverlaysFlow = liveOverlaysFlow)
        }

        // Collapsible Verbose Decision Stream (last 40 lines, monospace tnum)
        item(key = "detect_verbose_stream") {
            VerboseDecisionStreamCard(
                verboseLogsFlow = verboseLogsFlow,
                cameraId = camera.id,
                bothCamerasScope = bothCamerasScope,
                expanded = verboseExpanded,
                onToggleExpanded = { verboseExpanded = !verboseExpanded },
                onClear = onClearVerboseLogs
            )
        }

        // Active Filter Chips: All | Person | Pets | Vehicles | Bags | Motion | Cross-Cam
        item(key = "detect_filter_row") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                DetectFilterChip.entries.forEach { chip ->
                    val active = chip == filter
                    Box(
                        modifier = Modifier
                            .height(48.dp)
                            .clickable { filter = chip }
                            .testTag("detect_filter_${chip.name.lowercase()}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = chip.label,
                            color = if (active) colors.onAccentPrimary else colors.textSecondary,
                            fontFamily = SansFontFamily,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(if (active) colors.accentPrimary else colors.surface)
                                .border(1.dp, if (active) Color.Transparent else colors.hairline, RoundedCornerShape(999.dp))
                                .padding(horizontal = 12.dp, vertical = 7.dp)
                        )
                    }
                }
            }
        }

        if (filteredEvents.isEmpty()) {
            item(key = "detect_empty_events") {
                HairlineCard(shapeRadiusDp = 16, modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text("No events matching filter", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Enable Live AI above or Watch: ON from Home to record local detections.",
                            color = colors.textSecondary,
                            fontFamily = SansFontFamily,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        } else {
            items(items = filteredEvents, key = { it.id }, contentType = { "detect_event_card" }) { ev ->
                val camName = remember(allCameras, ev.cameraDid) {
                    allCameras.firstOrNull { it.did == ev.cameraDid || it.id == ev.cameraDid }
                        ?.let { formatTitleCaseCameraName(it.displayName) }
                        ?: formatTitleCaseCameraName(ev.cameraDid)
                }
                val onAsk = remember(ev.id, onAskAiVideo) { { onAskAiVideo(ev) } }
                val onOpen = remember(ev.cameraDid, onOpenInTimeline) { { onOpenInTimeline(ev.cameraDid) } }
                val onDel = remember(ev.id, onDeleteEvent) { { onDeleteEvent(ev) } }
                CompactEventCard(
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

@Composable
private fun LiveDetectionNowCard(
    cameraId: String,
    liveOverlaysFlow: StateFlow<Map<String, LiveOverlayState>>
) {
    val colors = MiCamThemeTokens.colors
    val overlays by liveOverlaysFlow.collectAsStateWithLifecycle()
    val overlay = overlays[cameraId]
    val numStyle = TextStyle(fontFamily = MonoFontFamily, fontSize = 10.sp, fontFeatureSettings = "tnum", color = colors.textPrimary)

    HairlineCard(shapeRadiusDp = 16, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Live Detection Now",
                    color = colors.textPrimary,
                    fontFamily = SansFontFamily,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = if (overlay?.irSuppressed == true) "IR_FLASH SUPPRESSED" else "thr ${"%.2f".format(Locale.US, overlay?.threshold ?: 0.45f)}",
                    color = if (overlay?.irSuppressed == true) colors.amber else colors.textTertiary,
                    style = numStyle.copy(fontSize = 9.sp, fontWeight = FontWeight.SemiBold)
                )
            }

            // Metrics grid row
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                MetricCell("Motion", "${"%.1f".format(Locale.US, overlay?.motionPct ?: 0f)}%")
                MetricCell("Clusters", "${overlay?.clusterCount ?: 0}")
                MetricCell("Infer", "${overlay?.inferenceMs ?: 0}ms")
                MetricCell("FPS", "${"%.1f".format(Locale.US, overlay?.activeFps ?: 0f)}")
                MetricCell("Dropped", "${overlay?.droppedFrames ?: 0}")
            }

            HorizontalDivider(color = colors.hairline)

            val dets = overlay?.detections.orEmpty()
            if (dets.isEmpty()) {
                val mBox = overlay?.motionBoxes?.firstOrNull()
                Text(
                    text = if (mBox != null) {
                        String.format(
                            Locale.US,
                            "Motion cluster [x:%.2f–%.2f, y:%.2f–%.2f] · awaiting T2",
                            mBox.x1, mBox.x2, mBox.y1, mBox.y2
                        )
                    } else {
                        "No objects in frame — toggle Live AI above to scan ~4 fps"
                    },
                    color = colors.textSecondary,
                    style = numStyle
                )
            } else {
                dets.take(4).forEach { det ->
                    val zone = ZoneAndCoordMapper.zoneNameForBox(det.bbox)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${det.label} ${(det.confidence * 100).toInt()}% · $zone",
                            color = colors.textPrimary,
                            style = numStyle.copy(fontWeight = FontWeight.SemiBold)
                        )
                        Text(
                            text = String.format(Locale.US, "x:%.2f–%.2f y:%.2f–%.2f", det.bbox.x1, det.bbox.x2, det.bbox.y1, det.bbox.y2),
                            color = colors.textSecondary,
                            style = numStyle.copy(fontSize = 9.sp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricCell(label: String, value: String) {
    val colors = MiCamThemeTokens.colors
    Column(horizontalAlignment = Alignment.Start) {
        Text(label, color = colors.textTertiary, fontFamily = MonoFontFamily, fontSize = 9.sp)
        Text(
            value,
            color = colors.textPrimary,
            style = TextStyle(fontFamily = MonoFontFamily, fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum")
        )
    }
}

@Composable
private fun VerboseDecisionStreamCard(
    verboseLogsFlow: StateFlow<List<VerboseDecisionEntry>>,
    cameraId: String,
    bothCamerasScope: Boolean,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onClear: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    val allLogs by verboseLogsFlow.collectAsStateWithLifecycle()
    val visibleLogs = remember(allLogs, cameraId, bothCamerasScope) {
        if (bothCamerasScope) allLogs
        else allLogs.filter { it.cameraId == cameraId || it.cameraId == "global" }
    }

    HairlineCard(shapeRadiusDp = 16, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpanded),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Verbose Decision Stream (${visibleLogs.size})",
                        color = colors.textPrimary,
                        fontFamily = SansFontFamily,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = colors.textSecondary,
                        modifier = Modifier.size(16.dp)
                    )
                }
                Text(
                    text = "Clear",
                    color = WarmBlueAccent,
                    fontFamily = MonoFontFamily,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onClear)
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 180.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.surfaceSubtle)
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    if (visibleLogs.isEmpty()) {
                        Text(
                            text = "No pipeline decisions logged yet.",
                            color = colors.textTertiary,
                            fontFamily = MonoFontFamily,
                            fontSize = 9.sp
                        )
                    } else {
                        visibleLogs.take(40).forEach { entry ->
                            val lineColor = when (entry.level) {
                                VerboseDecisionLevel.PASS -> colors.emerald
                                VerboseDecisionLevel.MOTION -> MotionOrange
                                VerboseDecisionLevel.SUPPRESSED -> colors.amber
                                VerboseDecisionLevel.SKIP -> colors.textTertiary
                                VerboseDecisionLevel.INFO -> colors.textSecondary
                            }
                            Text(
                                text = entry.line,
                                color = lineColor,
                                style = TextStyle(
                                    fontFamily = MonoFontFamily,
                                    fontSize = 9.sp,
                                    lineHeight = 12.sp,
                                    fontFeatureSettings = "tnum"
                                ),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactEventCard(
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

    HairlineCard(shapeRadiusDp = 16, modifier = Modifier.fillMaxWidth()) {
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
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                    if (showBoxes && bbox != null) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            drawRoundRect(
                                color = boxColor,
                                topLeft = Offset(bbox.x1 * size.width, bbox.y1 * size.height),
                                size = Size((bbox.width * size.width).coerceAtLeast(8f), (bbox.height * size.height).coerceAtLeast(8f)),
                                cornerRadius = CornerRadius(8f, 8f),
                                style = Stroke(width = 4f)
                            )
                            drawCircle(
                                color = boxColor,
                                radius = 5f,
                                center = Offset(bbox.cx * size.width, bbox.cy * size.height)
                            )
                        }
                        Text(
                            text = "${event.label.uppercase()} ${(event.confidence * 100).toInt()}% · ${event.zoneName}",
                            color = Color.White,
                            fontFamily = MonoFontFamily,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(8.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(boxColor.copy(alpha = 0.88f))
                                .padding(horizontal = 7.dp, vertical = 3.dp)
                        )
                    }
                    if (event.aiSuspicious || event.kind == SurveillanceKind.CROSS_CAM.name) {
                        Row(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(8.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(AlertRed.copy(alpha = 0.9f))
                                .padding(horizontal = 7.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = if (event.kind == SurveillanceKind.CROSS_CAM.name) Icons.Rounded.Link else Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(11.dp)
                            )
                            Text(
                                text = if (event.kind == SurveillanceKind.CROSS_CAM.name) "CROSS-CAM" else "REVIEW",
                                color = Color.White,
                                fontFamily = MonoFontFamily,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }

            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = caption,
                    color = colors.textPrimary,
                    style = TextStyle(fontFamily = MonoFontFamily, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum")
                )
                if (!event.aiNote.isNullOrBlank()) {
                    Text(
                        text = event.aiNote,
                        color = colors.textSecondary,
                        fontFamily = SansFontFamily,
                        fontSize = 11.sp
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SmallActionPill(icon = Icons.Rounded.AutoAwesome, label = "Ask AI Video", enabled = !isGeminiBusy, tint = colors.warmGold, onClick = onAskAiVideo)
                        SmallActionPill(icon = Icons.Rounded.Timeline, label = "Timeline", enabled = true, tint = colors.textSecondary, onClick = onOpenInTimeline)
                    }
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete event", tint = colors.textTertiary, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun SmallActionPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean,
    tint: Color,
    onClick: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    Box(
        modifier = Modifier
            .height(48.dp)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(colors.surfaceSubtle)
                .border(1.dp, colors.hairline, RoundedCornerShape(999.dp))
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(13.dp))
            Text(label, color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
fun CameraAskAiTabContent(
    camera: CameraDeviceState,
    bothCamerasScope: Boolean,
    onSetScopeBoth: (Boolean) -> Unit,
    quotaSnapshot: GeminiQuotaGuard.QuotaSnapshot,
    summaries: List<SurveillanceSummaryEntity>,
    messages: List<SurveillanceQaMessage>,
    redFlags: List<RedFlagFinding>,
    isBusy: Boolean,
    hasApiKey: Boolean,
    onGenerateCustomSummary: (startMs: Long, endMs: Long, cameraFilter: String) -> Unit,
    onAskQuestion: (String) -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MiCamThemeTokens.colors
    var prompt by remember { mutableStateOf("") }
    var summariesExpanded by remember { mutableStateOf(false) }
    var selectedRangeIdx by remember { mutableIntStateOf(2) }
    val rangeLabels = listOf("1h", "6h", "Today", "Yesterday")
    val quickPrompts = listOf(
        "When did the milkman come?",
        "Anything suspicious today?",
        "Summary last 2 hours"
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .navigationBarsPadding()
    ) {
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Scope toggle + AI X / Y today · Free Tier pill
            item(key = "ai_top_bar") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ScopeSegmentPill(bothSelected = bothCamerasScope, onSelect = onSetScopeBoth)
                    val isExhausted = quotaSnapshot.remainingToday <= 0 || !quotaSnapshot.rateLimitedMessage.isNullOrBlank()
                    Text(
                        text = "AI ${quotaSnapshot.usedToday} / ${quotaSnapshot.dailyCap} today · Free Tier",
                        color = if (isExhausted) colors.crimson else colors.emerald,
                        style = TextStyle(
                            fontFamily = MonoFontFamily,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum"
                        ),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (isExhausted) colors.crimsonContainer else colors.emeraldContainer)
                            .border(
                                1.dp,
                                (if (isExhausted) colors.crimson else colors.emerald).copy(alpha = 0.35f),
                                RoundedCornerShape(999.dp)
                            )
                            .clickable(onClick = onOpenSettings)
                            .padding(horizontal = 9.dp, vertical = 6.dp)
                    )
                }
            }

            // Collapsible Summaries card (Hourly/Daily digests + Custom From-To summary)
            item(key = "ai_summaries_card") {
                HairlineCard(shapeRadiusDp = 16, modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { summariesExpanded = !summariesExpanded },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Icon(Icons.Rounded.Schedule, contentDescription = null, tint = colors.warmGold, modifier = Modifier.size(15.dp))
                                Text("Summaries (${summaries.size})", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                            Icon(
                                imageVector = if (summariesExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = colors.textSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                        }

                        AnimatedVisibility(visible = summariesExpanded) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    rangeLabels.forEachIndexed { idx, label ->
                                        val active = idx == selectedRangeIdx
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(48.dp)
                                                .clickable { selectedRangeIdx = idx },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = label,
                                                color = if (active) colors.onAccentPrimary else colors.textSecondary,
                                                fontFamily = SansFontFamily,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                textAlign = TextAlign.Center,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(if (active) colors.accentPrimary else colors.surfaceSubtle)
                                                    .padding(vertical = 8.dp)
                                            )
                                        }
                                    }
                                }
                                Button(
                                    onClick = {
                                        if (!hasApiKey) onOpenSettings()
                                        else {
                                            val (s, e) = computeSummaryRangeMs(selectedRangeIdx)
                                            val filter = if (bothCamerasScope) "BOTH" else camera.id
                                            onGenerateCustomSummary(s, e, filter)
                                        }
                                    },
                                    enabled = !isBusy,
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = colors.accentPrimary, contentColor = colors.onAccentPrimary),
                                    modifier = Modifier.fillMaxWidth().height(48.dp)
                                ) {
                                    Text(if (hasApiKey) "Generate Summary (1 AI call)" else "Add Gemini Key in Settings", fontSize = 12.sp)
                                }
                                summaries.take(4).forEach { s ->
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(colors.surfaceSubtle)
                                            .padding(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        Text(
                                            text = "${s.scope} · ${ZoneAndCoordMapper.formatShortDateTimeIst(s.startMs)} → ${ZoneAndCoordMapper.formatShortDateTimeIst(s.endMs)}",
                                            color = colors.warmGold,
                                            fontFamily = MonoFontFamily,
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Text(s.summaryText, color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 11.sp, lineHeight = 16.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Local Red Flags strip (0 API calls)
            if (redFlags.isNotEmpty()) {
                item(key = "ai_local_flags") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.amberContainer)
                            .border(1.dp, colors.amber.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = colors.amber, modifier = Modifier.size(14.dp))
                        Text(
                            text = "${redFlags.size} local red flag(s) in last 24h (0 API calls)",
                            color = colors.textPrimary,
                            fontFamily = MonoFontFamily,
                            fontSize = 10.sp
                        )
                    }
                }
            }

            // Quick prompt chips
            item(key = "ai_quick_prompts") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    quickPrompts.forEach { q ->
                        Box(
                            modifier = Modifier
                                .height(48.dp)
                                .clickable(enabled = !isBusy) { onAskQuestion(q) },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = q,
                                color = colors.textPrimary,
                                fontFamily = SansFontFamily,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(colors.surface)
                                    .border(1.dp, colors.hairline, RoundedCornerShape(999.dp))
                                    .padding(horizontal = 12.dp, vertical = 7.dp)
                            )
                        }
                    }
                }
            }

            // Chat messages
            items(items = messages, key = { it.id }) { msg ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (msg.isUser) Arrangement.End else Arrangement.Start
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth(0.90f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                when {
                                    msg.isUser -> colors.accentPrimary
                                    msg.isError -> colors.crimsonContainer
                                    else -> colors.surface
                                }
                            )
                            .border(1.dp, if (msg.isUser) Color.Transparent else colors.hairline, RoundedCornerShape(14.dp))
                            .padding(11.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = msg.text,
                            color = when {
                                msg.isUser -> colors.onAccentPrimary
                                msg.isError -> colors.crimson
                                else -> colors.textPrimary
                            },
                            fontFamily = SansFontFamily,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                        if (msg.citedEventIds.isNotEmpty()) {
                            Text(
                                text = "Cited ${msg.citedEventIds.size} event(s)",
                                color = colors.textTertiary,
                                fontFamily = MonoFontFamily,
                                fontSize = 9.sp
                            )
                        }
                    }
                }
            }
        }

        // Pinned input bar above keyboard
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.canvas)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                placeholder = {
                    Text(
                        text = if (hasApiKey) "Ask about ${if (bothCamerasScope) "both cameras" else formatTitleCaseCameraName(camera.displayName)}…" else "Ask for local red flags…",
                        fontSize = 12.sp
                    )
                },
                singleLine = true,
                modifier = Modifier
                    .weight(1f)
                    .testTag("control_qa_input")
            )
            IconButton(
                enabled = !isBusy && prompt.isNotBlank(),
                onClick = {
                    val q = prompt
                    prompt = ""
                    onAskQuestion(q)
                },
                modifier = Modifier.testTag("control_qa_send_btn")
            ) {
                if (isBusy) {
                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                } else {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Send,
                        contentDescription = "Ask AI",
                        tint = if (prompt.isNotBlank()) colors.textPrimary else colors.textTertiary
                    )
                }
            }
        }
    }
}

@Composable
private fun ScopeSegmentPill(
    bothSelected: Boolean,
    onSelect: (Boolean) -> Unit
) {
    val colors = MiCamThemeTokens.colors
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(colors.surface)
            .border(1.dp, colors.hairlineStrong, RoundedCornerShape(999.dp))
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "This Cam",
            color = if (!bothSelected) colors.onAccentPrimary else colors.textSecondary,
            fontFamily = MonoFontFamily,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(if (!bothSelected) colors.accentPrimary else Color.Transparent)
                .clickable { onSelect(false) }
                .padding(horizontal = 9.dp, vertical = 6.dp)
        )
        Text(
            text = "Both Cams",
            color = if (bothSelected) colors.onAccentPrimary else colors.textSecondary,
            fontFamily = MonoFontFamily,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(if (bothSelected) colors.accentPrimary else Color.Transparent)
                .clickable { onSelect(true) }
                .padding(horizontal = 9.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun CompactToggleChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    tag: String
) {
    val colors = MiCamThemeTokens.colors
    Box(
        modifier = Modifier
            .height(48.dp)
            .clickable(onClick = onClick)
            .testTag(tag),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (active) colors.emerald else colors.textSecondary,
            fontFamily = MonoFontFamily,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(if (active) colors.emeraldContainer else colors.surface)
                .border(1.dp, if (active) colors.emerald.copy(alpha = 0.45f) else colors.hairlineStrong, RoundedCornerShape(999.dp))
                .padding(horizontal = 10.dp, vertical = 7.dp)
        )
    }
}

private fun computeSummaryRangeMs(idx: Int): Pair<Long, Long> {
    val now = System.currentTimeMillis()
    val tz = TimeZone.getTimeZone("Asia/Kolkata")
    return when (idx) {
        0 -> (now - 3_600_000L) to now
        1 -> (now - 6L * 3_600_000L) to now
        2 -> {
            val cal = Calendar.getInstance(tz).apply {
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            cal.timeInMillis to now
        }
        else -> {
            val cal = Calendar.getInstance(tz).apply {
                add(Calendar.DAY_OF_MONTH, -1)
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val start = cal.timeInMillis
            start to (start + 86_400_000L - 1L)
        }
    }
}

@Composable
internal fun DetectionModelSelectorCard(
    modelStatus: SurveillanceModelStatus,
    onSelectModel: (String) -> Unit,
    onDownloadModel: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MiCamThemeTokens.colors
    var expanded by remember { mutableStateOf(false) }
    val selectedSpec = remember(modelStatus.selectedModelId) {
        DetectionModelCatalog.specFor(modelStatus.selectedModelId)
    }
    val isDownloading = modelStatus.state == SurveillanceModelState.DOWNLOADING
    val isReady = modelStatus.state == SurveillanceModelState.READY
    val statusBadgeText = when (modelStatus.state) {
        SurveillanceModelState.READY -> "READY"
        SurveillanceModelState.DOWNLOADING -> "${modelStatus.progressPct}%"
        SurveillanceModelState.ERROR -> "ERROR"
        SurveillanceModelState.NOT_INSTALLED -> "NOT INSTALLED"
    }
    val statusBadgeFg = when (modelStatus.state) {
        SurveillanceModelState.READY -> colors.emerald
        SurveillanceModelState.DOWNLOADING -> colors.amber
        SurveillanceModelState.ERROR -> colors.crimson
        SurveillanceModelState.NOT_INSTALLED -> colors.textSecondary
    }
    val statusBadgeBg = when (modelStatus.state) {
        SurveillanceModelState.READY -> colors.emeraldContainer
        SurveillanceModelState.DOWNLOADING -> colors.amberContainer
        SurveillanceModelState.ERROR -> colors.crimsonContainer
        SurveillanceModelState.NOT_INSTALLED -> colors.surfaceSubtle
    }

    HairlineCard(shapeRadiusDp = 16, modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Object Detection Model",
                    color = colors.textPrimary,
                    fontFamily = SansFontFamily,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = statusBadgeText,
                    color = statusBadgeFg,
                    style = TextStyle(
                        fontFamily = MonoFontFamily,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum"
                    ),
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(statusBadgeBg)
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }

            Box(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.surfaceSubtle)
                        .border(1.dp, colors.hairlineStrong, RoundedCornerShape(12.dp))
                        .clickable(enabled = !isDownloading) { expanded = true }
                        .padding(horizontal = 10.dp)
                        .testTag("surv_model_dropdown"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "${selectedSpec.displayName} (${selectedSpec.sizeLabel})",
                                color = colors.textPrimary,
                                fontFamily = SansFontFamily,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            Text(
                                text = selectedSpec.shortBadge,
                                color = WarmBlueAccent,
                                fontFamily = MonoFontFamily,
                                fontSize = 8.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(WarmBlueAccent.copy(alpha = 0.14f))
                                    .padding(horizontal = 5.dp, vertical = 1.dp)
                            )
                        }
                        Text(
                            text = selectedSpec.detailText,
                            color = colors.textTertiary,
                            fontFamily = MonoFontFamily,
                            fontSize = 9.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Icon(
                        imageVector = Icons.Rounded.ArrowDropDown,
                        contentDescription = "Select detection model",
                        tint = colors.textSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }

                DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false }
                ) {
                    DetectionModelCatalog.models.forEach { spec ->
                        val isSelected = spec.id == selectedSpec.id
                        val isInstalled = spec.id in modelStatus.installedModelIds
                        DropdownMenuItem(
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = spec.displayName,
                                            color = colors.textPrimary,
                                            fontFamily = SansFontFamily,
                                            fontSize = 12.sp,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold
                                        )
                                        Text(
                                            text = spec.sizeLabel,
                                            color = colors.textSecondary,
                                            fontFamily = MonoFontFamily,
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        if (isInstalled) {
                                            Icon(
                                                imageVector = Icons.Rounded.CheckCircle,
                                                contentDescription = "Installed",
                                                tint = colors.emerald,
                                                modifier = Modifier.size(13.dp)
                                            )
                                        }
                                    }
                                    Text(
                                        text = "${spec.shortBadge} • ${spec.detailText}",
                                        color = colors.textSecondary,
                                        fontFamily = MonoFontFamily,
                                        fontSize = 9.sp,
                                        maxLines = 2
                                    )
                                }
                            },
                            onClick = {
                                expanded = false
                                onSelectModel(spec.id)
                            },
                            modifier = Modifier.testTag("surv_model_option_${spec.id}")
                        )
                    }
                }
            }

            if (isDownloading) {
                LinearProgressIndicator(
                    progress = { (modelStatus.progressPct / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = modelStatus.sourceLabel,
                    color = colors.textSecondary,
                    fontFamily = MonoFontFamily,
                    fontSize = 10.sp
                )
            } else if (!isReady) {
                if (!modelStatus.errorMessage.isNullOrBlank()) {
                    Text(
                        text = modelStatus.errorMessage,
                        color = colors.crimson,
                        fontFamily = MonoFontFamily,
                        fontSize = 10.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Button(
                    onClick = { onDownloadModel(selectedSpec.id) },
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accentPrimary,
                        contentColor = colors.onAccentPrimary
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("surv_model_download_btn")
                ) {
                    Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Download ${selectedSpec.displayName} (${selectedSpec.sizeLabel})", fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            } else {
                Text(
                    text = buildString {
                        append(selectedSpec.shortBadge)
                        if (modelStatus.sizeMb > 0f) append(" • ${"%.1f".format(Locale.US, modelStatus.sizeMb)} MB on disk")
                        if (modelStatus.sha256Prefix.isNotBlank()) append(" • sha256:${modelStatus.sha256Prefix}")
                    },
                    color = colors.textSecondary,
                    fontFamily = MonoFontFamily,
                    fontSize = 9.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
