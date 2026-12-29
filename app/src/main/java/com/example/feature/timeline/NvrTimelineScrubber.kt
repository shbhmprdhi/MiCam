package com.example.feature.timeline

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.data.db.ClipLedgerEntity
import com.example.core.data.db.MissingGapEntity
import com.example.ui.components.HairlineCard
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily
import com.example.ui.theme.WarmBlueAccent
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Custom Compose Canvas NVR Timeline Scrubber:
 * - Pinch-to-zoom (`24h` -> `1h` -> `5m`)
 * - Momentum fling scrubbing with fixed center playhead
 * - Tabular monospace `HH:mm:ss`
 * - `< Date >` stepper and `|<` / `>|` clip jump buttons
 * - Tonal footage bars + hatched amber/grey `MISSING` power-cut bands
 */
@Composable
fun NvrTimelineScrubber(
    selectedDateKey: String,
    playheadSecOfDay: Int,
    clips: List<ClipLedgerEntity>,
    gaps: List<MissingGapEntity>,
    surveillanceMarkers: List<com.example.feature.surveillance.TimelineEventMarker> = emptyList(),
    onPlayheadChanged: (Int) -> Unit,
    onStepDate: (Int) -> Unit,
    onJumpPrevious: () -> Unit,
    onJumpNext: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MiCamThemeTokens.colors
    val scope = rememberCoroutineScope()
    val decay = remember { exponentialDecay<Float>(frictionMultiplier = 1.6f) }
    val playheadAnim = remember { Animatable(playheadSecOfDay.toFloat()) }

    // Visible span in seconds: 86400 (24h) -> 3600 (1h) -> 300 (5m)
    var visibleSpanSec by remember { mutableFloatStateOf(3600f) }
    var canvasWidthPx by remember { mutableFloatStateOf(1080f) }

    val isToday = remember(selectedDateKey) { selectedDateKey == TimelineFormatters.todayIstDateKey() }
    val nextDateDisabled = remember(selectedDateKey) {
        TimelineFormatters.isFutureDateKey(TimelineFormatters.shiftDateKey(selectedDateKey, 1))
    }
    val maxSecOfDay = if (isToday) TimelineFormatters.nowSecondOfDayIst().toFloat() else 86_399f

    LaunchedEffect(playheadSecOfDay, maxSecOfDay) {
        val clamped = playheadSecOfDay.toFloat().coerceIn(0f, maxSecOfDay)
        if (!playheadAnim.isRunning && kotlin.math.abs(playheadAnim.value - clamped) > 2f) {
            playheadAnim.snapTo(clamped)
        }
    }

    val zoomLabel = when {
        visibleSpanSec >= 43_200f -> "24h"
        visibleSpanSec >= 1_800f -> "1h"
        else -> "5m"
    }

    val clipSpans = remember(clips) {
        clips.map { clip ->
            val start = TimelineFormatters.secondOfDayFromEpochSec(clip.rdtStartSec)
            val end = (start + clip.durationSec.coerceAtLeast(60)).coerceAtMost(86_400)
            Triple(start, end, !clip.localPath.isNullOrBlank())
        }
    }
    val gapSpans = remember(gaps) {
        gaps.map { gap ->
            val start = TimelineFormatters.secondOfDayFromEpochSec(gap.gapStartMs / 1000L)
            val end = TimelineFormatters.secondOfDayFromEpochSec(gap.gapEndMs / 1000L)
                .let { if (it <= start) 86_400 else it }
            start to end
        }
    }

    HairlineCard(modifier = modifier.fillMaxWidth(), shapeRadiusDp = 18) {
        Column(modifier = Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            // Top bar: < Date >, HH:mm:ss playhead readout, zoom pill, |< >| jumps
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { onStepDate(-1) }) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, contentDescription = "Previous date", tint = colors.textPrimary)
                    }
                    Text(
                        text = TimelineFormatters.formatReadableDate(selectedDateKey),
                        color = colors.textPrimary,
                        fontFamily = SansFontFamily,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    IconButton(
                        enabled = !nextDateDisabled,
                        onClick = { onStepDate(1) },
                        modifier = Modifier.testTag("timeline_next_date_btn")
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = "Next date",
                            tint = if (nextDateDisabled) colors.textTertiary.copy(alpha = 0.3f) else colors.textPrimary
                        )
                    }
                }

                PlayheadTimeReadout(
                    secProvider = { playheadAnim.value.roundToInt() },
                    textColor = colors.textPrimary
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                    val zoomShape = RoundedCornerShape(8.dp)
                    Box(
                        modifier = Modifier
                            .clip(zoomShape)
                            .background(colors.surfaceSubtle)
                            .border(1.dp, colors.hairline, zoomShape)
                            .clickable {
                                visibleSpanSec = when {
                                    visibleSpanSec >= 43_200f -> 3600f
                                    visibleSpanSec >= 1_800f -> 300f
                                    else -> 86_400f
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 10.dp)
                            .testTag("timeline_zoom_pill")
                    ) {
                        Text(
                            zoomLabel,
                            color = colors.textPrimary,
                            fontFamily = MonoFontFamily,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    IconButton(onClick = onJumpPrevious, modifier = Modifier.testTag("timeline_jump_prev_btn")) {
                        Icon(Icons.Rounded.SkipPrevious, contentDescription = "Previous clip", tint = colors.textPrimary, modifier = Modifier.size(20.dp))
                    }
                    IconButton(onClick = onJumpNext, modifier = Modifier.testTag("timeline_jump_next_btn")) {
                        Icon(Icons.Rounded.SkipNext, contentDescription = "Next clip", tint = colors.textPrimary, modifier = Modifier.size(20.dp))
                    }
                }
            }

            // Custom Canvas ruler with pinch-zoom + momentum fling
            val tickColor = colors.hairlineStrong
            val localColor = colors.emerald
            val sdColor = WarmBlueAccent
            val gapFill = colors.amber.copy(alpha = 0.22f)
            val gapHatch = colors.amber.copy(alpha = 0.72f)
            val needleColor = colors.crimson
            val bgTrack = colors.surfaceSubtle

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp)
                    .padding(horizontal = 8.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(bgTrack)
                    .border(1.dp, colors.hairline, RoundedCornerShape(12.dp))
                    .onSizeChanged { if (it.width > 0) canvasWidthPx = it.width.toFloat() }
                    .pointerInput(Unit) {
                        detectTransformGestures { _, _, zoom, _ ->
                            if (zoom != 1f) {
                                visibleSpanSec = (visibleSpanSec / zoom).coerceIn(300f, 86_400f)
                            }
                        }
                    }
                    .pointerInput(visibleSpanSec, canvasWidthPx, maxSecOfDay) {
                        val tracker = VelocityTracker()
                        awaitPointerEventScope {
                            while (true) {
                                val down = awaitPointerEvent().changes.firstOrNull { it.pressed } ?: continue
                                scope.launch { playheadAnim.stop() }
                                tracker.resetTracking()
                                val currentMax = if (isToday) TimelineFormatters.nowSecondOfDayIst().toFloat() else 86_399f
                                horizontalDrag(down.id) { change ->
                                    val dx = change.positionChange().x
                                    change.consume()
                                    tracker.addPosition(change.uptimeMillis, change.position)
                                    val secPerPx = visibleSpanSec / canvasWidthPx.coerceAtLeast(1f)
                                    val target = (playheadAnim.value - dx * secPerPx).coerceIn(0f, currentMax)
                                    scope.launch {
                                        playheadAnim.snapTo(target)
                                        onPlayheadChanged(target.roundToInt())
                                    }
                                }
                                val vx = tracker.calculateVelocity().x
                                val secPerPx = visibleSpanSec / canvasWidthPx.coerceAtLeast(1f)
                                val velocitySec = -vx * secPerPx
                                if (kotlin.math.abs(velocitySec) > 40f) {
                                    scope.launch {
                                        playheadAnim.animateDecay(velocitySec, decay) {
                                            val clamped = value.coerceIn(0f, currentMax)
                                            onPlayheadChanged(clamped.roundToInt())
                                        }
                                        val finalSec = playheadAnim.value.coerceIn(0f, currentMax)
                                        playheadAnim.snapTo(finalSec)
                                        onPlayheadChanged(finalSec.roundToInt())
                                    }
                                }
                            }
                        }
                    }
                    .testTag("timeline_canvas_scrubber")
            ) {
                Canvas(modifier = Modifier.fillMaxWidth().height(64.dp)) {
                    val w = size.width
                    val h = size.height
                    val centerSec = playheadAnim.value.coerceIn(0f, 86_399f)
                    val startSec = centerSec - visibleSpanSec / 2f
                    val endSec = centerSec + visibleSpanSec / 2f
                    val pxPerSec = w / visibleSpanSec

                    // 1. Footage bars (continuous blue=SD, emerald=locally cached)
                    val barTop = h * 0.42f
                    val barHeight = h * 0.40f
                    for ((cs, ce, isLocal) in clipSpans) {
                        if (ce < startSec || cs > endSec) continue
                        val x1 = ((cs - startSec) * pxPerSec).coerceAtLeast(0f)
                        val x2 = ((ce - startSec) * pxPerSec).coerceAtMost(w)
                        val bw = (x2 - x1).coerceAtLeast(2f)
                        drawRect(
                            color = if (isLocal) localColor else sdColor.copy(alpha = 0.78f),
                            topLeft = Offset(x1, barTop),
                            size = Size(bw, barHeight)
                        )
                    }

                    // 2. Hatched amber/grey MISSING power-cut bands
                    for ((gs, ge) in gapSpans) {
                        if (ge < startSec || gs > endSec) continue
                        val x1 = ((gs - startSec) * pxPerSec).coerceAtLeast(0f)
                        val x2 = ((ge - startSec) * pxPerSec).coerceAtMost(w)
                        if (x2 - x1 < 2f) continue
                        drawRect(
                            color = gapFill,
                            topLeft = Offset(x1, barTop - 4f),
                            size = Size(x2 - x1, barHeight + 8f)
                        )
                        var hx = x1
                        while (hx < x2) {
                            drawLine(
                                color = gapHatch,
                                start = Offset(hx, barTop + barHeight + 4f),
                                end = Offset((hx + 10f).coerceAtMost(x2), barTop - 4f),
                                strokeWidth = 2f
                            )
                            hx += 12f
                        }
                    }

                    // 3. Ruler ticks (major/minor scaled by zoom)
                    val majorStep = when {
                        visibleSpanSec >= 43_200f -> 3600 // 1h
                        visibleSpanSec >= 1_800f -> 300   // 5m
                        else -> 60                        // 1m
                    }
                    val minorStep = majorStep / 4
                    val firstTick = (startSec.toInt() / minorStep) * minorStep
                    var t = firstTick
                    while (t <= endSec.toInt() + minorStep) {
                        if (t in 0..86_400) {
                            val tx = (t - startSec) * pxPerSec
                            val isMajor = t % majorStep == 0
                            drawLine(
                                color = if (isMajor) tickColor else tickColor.copy(alpha = 0.45f),
                                start = Offset(tx, 0f),
                                end = Offset(tx, if (isMajor) h * 0.28f else h * 0.16f),
                                strokeWidth = if (isMajor) 2f else 1f
                            )
                        }
                        t += minorStep
                    }

                    // 3b. Color-coded On-Device Surveillance Marker Ticks
                    for (marker in surveillanceMarkers) {
                        val ms = marker.secOfDay.toFloat()
                        if (ms < startSec || ms > endSec) continue
                        val mx = (ms - startSec) * pxPerSec
                        val tickColorMarker = when {
                            marker.aiSuspicious || marker.kind == "CROSS_CAM" -> Color(0xFFEF4444)
                            marker.label.equals("person", ignoreCase = true) -> Color(0xFF3B82F6)
                            com.example.feature.surveillance.CocoCategory.categoryForLabel(marker.label) ==
                                com.example.feature.surveillance.CocoCategory.PETS -> Color(0xFF22C55E)
                            com.example.feature.surveillance.CocoCategory.categoryForLabel(marker.label) ==
                                com.example.feature.surveillance.CocoCategory.VEHICLES -> Color(0xFFF59E0B)
                            else -> Color(0xFFF97316)
                        }
                        drawLine(
                            color = tickColorMarker,
                            start = Offset(mx, h * 0.30f),
                            end = Offset(mx, h * 0.92f),
                            strokeWidth = 4f
                        )
                        drawCircle(
                            color = tickColorMarker,
                            radius = 4f,
                            center = Offset(mx, h * 0.28f)
                        )
                    }

                    // 4. Fixed Center Playhead Needle
                    val cx = w / 2f
                    drawLine(
                        color = needleColor,
                        start = Offset(cx, 0f),
                        end = Offset(cx, h),
                        strokeWidth = 3f
                    )
                    drawCircle(
                        color = needleColor,
                        radius = 5f,
                        center = Offset(cx, 5f)
                    )
                }
            }
        }
    }
}

@Composable
private fun PlayheadTimeReadout(
    secProvider: () -> Int,
    textColor: Color
) {
    Text(
        text = TimelineFormatters.formatSecondsOfDay(secProvider()),
        color = textColor,
        fontFamily = MonoFontFamily,
        fontSize = 14.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.testTag("timeline_playhead_time")
    )
}
