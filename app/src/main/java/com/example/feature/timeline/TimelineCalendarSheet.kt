package com.example.feature.timeline

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.components.HairlineCard
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily
import com.example.ui.theme.WarmBlueAccent

@Composable
fun TimelineWeeklyDateStrip(
    selectedDateKey: String,
    datesWithFootage: Set<String>,
    datesWithGaps: Set<String>,
    onSelectDate: (String) -> Unit,
    onOpenMonthlyCalendar: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MiCamThemeTokens.colors
    val weekDays = remember(selectedDateKey, datesWithFootage, datesWithGaps) {
        TimelineFormatters.buildWeekStrip(selectedDateKey, datesWithFootage, datesWithGaps)
    }

    HairlineCard(modifier = modifier.fillMaxWidth(), shapeRadiusDp = 18) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = TimelineFormatters.formatMonthYear(selectedDateKey),
                    color = colors.textPrimary,
                    fontFamily = SansFontFamily,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                val btnShape = RoundedCornerShape(10.dp)
                Row(
                    modifier = Modifier
                        .clip(btnShape)
                        .background(colors.surfaceSubtle)
                        .border(1.dp, colors.hairline, btnShape)
                        .clickable(onClick = onOpenMonthlyCalendar)
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                        .testTag("timeline_open_calendar_btn"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CalendarMonth,
                        contentDescription = "Open monthly calendar",
                        tint = colors.textPrimary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "Month",
                        color = colors.textPrimary,
                        fontFamily = SansFontFamily,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                weekDays.forEach { day ->
                    val isSelected = day.dateKey == selectedDateKey
                    val isEnabled = !day.isFuture && day.hasFootage
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isSelected) colors.accentPrimary else Color.Transparent)
                            .clickable(enabled = isEnabled) { onSelectDate(day.dateKey) }
                            .padding(vertical = 8.dp)
                            .testTag("timeline_day_${day.dateKey}"),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = day.dayNumber,
                            color = when {
                                isSelected -> colors.onAccentPrimary
                                !isEnabled -> colors.textTertiary.copy(alpha = 0.35f)
                                else -> colors.textPrimary
                            },
                            fontFamily = MonoFontFamily,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = day.dayOfWeekShort,
                            color = when {
                                isSelected -> colors.onAccentPrimary.copy(alpha = 0.8f)
                                !isEnabled -> colors.textTertiary.copy(alpha = 0.3f)
                                else -> colors.textTertiary
                            },
                            fontFamily = SansFontFamily,
                            fontSize = 10.sp
                        )
                        Spacer(Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            if (day.hasFootage) {
                                Box(
                                    modifier = Modifier
                                        .size(5.dp)
                                        .clip(CircleShape)
                                        .background(if (isSelected) colors.onAccentPrimary else WarmBlueAccent)
                                )
                            } else {
                                Spacer(Modifier.size(5.dp))
                            }
                            if (day.hasGaps) {
                                Box(
                                    modifier = Modifier
                                        .size(5.dp)
                                        .clip(CircleShape)
                                        .background(colors.amber)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimelineMonthlyCalendarSheet(
    visible: Boolean,
    selectedDateKey: String,
    datesWithFootage: Set<String>,
    datesWithGaps: Set<String>,
    onSelectDate: (String) -> Unit,
    onDismiss: () -> Unit
) {
    if (!visible) return
    val colors = MiCamThemeTokens.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var viewedMonthKey by remember(selectedDateKey) { mutableStateOf(selectedDateKey) }
    val monthGrid = remember(viewedMonthKey, datesWithFootage, datesWithGaps) {
        TimelineFormatters.buildMonthGrid(viewedMonthKey, datesWithFootage, datesWithGaps)
    }
    val headers = listOf("S", "M", "T", "W", "T", "F", "S")

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = colors.surface,
        contentColor = colors.textPrimary,
        scrimColor = Color.Black.copy(alpha = if (colors.isDark) 0.72f else 0.4f)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val nextMonthDisabled = TimelineFormatters.isCurrentOrFutureMonth(viewedMonthKey)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { viewedMonthKey = TimelineFormatters.shiftMonthKey(viewedMonthKey, -1) }) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, contentDescription = "Previous month", tint = colors.textPrimary)
                    }
                    Text(
                        text = TimelineFormatters.formatMonthYear(viewedMonthKey),
                        color = colors.textPrimary,
                        fontFamily = SansFontFamily,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    IconButton(
                        enabled = !nextMonthDisabled,
                        onClick = { viewedMonthKey = TimelineFormatters.shiftMonthKey(viewedMonthKey, 1) },
                        modifier = Modifier.testTag("calendar_next_month_btn")
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = "Next month",
                            tint = if (nextMonthDisabled) colors.textTertiary.copy(alpha = 0.3f) else colors.textPrimary
                        )
                    }
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, contentDescription = "Close calendar", tint = colors.textSecondary)
                }
            }

            Row(modifier = Modifier.fillMaxWidth()) {
                headers.forEach { h ->
                    Text(
                        text = h,
                        modifier = Modifier.weight(1f),
                        textAlign = TextAlign.Center,
                        color = colors.textTertiary,
                        fontFamily = MonoFontFamily,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            monthGrid.chunked(7).forEach { week ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    week.forEach { cell ->
                        val isSelected = cell.dateKey == selectedDateKey
                        val isEnabled = !cell.isFuture && cell.hasFootage
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .aspectRatio(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    when {
                                        isSelected -> colors.accentPrimary
                                        isEnabled && cell.inCurrentMonth -> WarmBlueAccent.copy(alpha = 0.14f)
                                        else -> Color.Transparent
                                    }
                                )
                                .border(
                                    width = if (isEnabled && !isSelected) 1.dp else 0.dp,
                                    color = if (isEnabled && !isSelected) WarmBlueAccent.copy(alpha = 0.35f) else Color.Transparent,
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .clickable(enabled = isEnabled) {
                                    onSelectDate(cell.dateKey)
                                    onDismiss()
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = cell.dayNumber,
                                    color = when {
                                        isSelected -> colors.onAccentPrimary
                                        !isEnabled -> colors.textTertiary.copy(alpha = 0.30f)
                                        !cell.inCurrentMonth -> colors.textTertiary.copy(alpha = 0.55f)
                                        else -> colors.textPrimary
                                    },
                                    fontFamily = MonoFontFamily,
                                    fontSize = 12.sp,
                                    fontWeight = if (cell.hasFootage || isSelected) FontWeight.Bold else FontWeight.Normal
                                )
                                if (cell.hasFootage || cell.hasGaps) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                        if (cell.hasFootage) {
                                            Box(
                                                modifier = Modifier
                                                    .size(4.dp)
                                                    .clip(CircleShape)
                                                    .background(if (isSelected) colors.onAccentPrimary else WarmBlueAccent)
                                            )
                                        }
                                        if (cell.hasGaps) {
                                            Box(
                                                modifier = Modifier
                                                    .size(4.dp)
                                                    .clip(CircleShape)
                                                    .background(colors.amber)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(WarmBlueAccent))
                    Text("RDT 6 footage", color = colors.textSecondary, fontFamily = SansFontFamily, fontSize = 11.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(colors.amber))
                    Text("Power cut / gap", color = colors.textSecondary, fontFamily = SansFontFamily, fontSize = 11.sp)
                }
                Spacer(Modifier.width(4.dp))
            }
        }
    }
}
