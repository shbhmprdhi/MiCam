package com.example.feature.surveillance

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.data.db.SurveillanceSummaryEntity
import com.example.ui.components.HairlineCard
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily
import java.util.Calendar
import java.util.TimeZone

@Composable
fun SurveillanceSummariesContent(
    summaries: List<SurveillanceSummaryEntity>,
    isBusy: Boolean,
    hasApiKey: Boolean,
    onGenerateCustomSummary: (startMs: Long, endMs: Long, cameraFilter: String) -> Unit,
    onOpenSettings: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    val rangeLabels = listOf("Last 1h", "Last 6h", "Today", "Yesterday")
    val cameraLabels = listOf("BOTH" to "Both Cams", "groundfloor" to "Ground", "mainfloor" to "Main")

    var selectedRangeIdx by remember { mutableIntStateOf(2) }
    var selectedCam by remember { mutableStateOf("BOTH") }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HairlineCard(modifier = Modifier.fillMaxWidth(), shapeRadiusDp = 18) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = colors.warmGold, modifier = Modifier.size(18.dp))
                    Text(
                        text = "Custom Timebound Summary",
                        color = colors.textPrimary,
                        fontFamily = SansFontFamily,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                // Quick range selector
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    rangeLabels.forEachIndexed { idx, label ->
                        val active = idx == selectedRangeIdx
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (active) colors.accentPrimary else colors.surfaceSubtle)
                                .border(1.dp, if (active) Color.Transparent else colors.hairline, RoundedCornerShape(10.dp))
                                .clickable { selectedRangeIdx = idx }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                color = if (active) colors.onAccentPrimary else colors.textSecondary,
                                fontFamily = SansFontFamily,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    }
                }

                // Camera filter row
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    cameraLabels.forEach { (key, label) ->
                        val active = key == selectedCam
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (active) colors.emeraldContainer else colors.surfaceSubtle)
                                .border(1.dp, if (active) colors.emerald.copy(alpha = 0.5f) else colors.hairline, RoundedCornerShape(10.dp))
                                .clickable { selectedCam = key }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                color = if (active) colors.emerald else colors.textSecondary,
                                fontFamily = SansFontFamily,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                Button(
                    onClick = {
                        if (!hasApiKey) {
                            onOpenSettings()
                        } else {
                            val (startMs, endMs) = computeRangeMs(selectedRangeIdx)
                            onGenerateCustomSummary(startMs, endMs, selectedCam)
                        }
                    },
                    enabled = !isBusy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accentPrimary,
                        contentColor = colors.onAccentPrimary
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("watch_generate_summary_btn")
                ) {
                    if (isBusy) {
                        CircularProgressIndicator(
                            color = colors.onAccentPrimary,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Summarizing…", fontFamily = SansFontFamily, fontSize = 13.sp)
                    } else {
                        Text(
                            text = if (hasApiKey) "Generate Summary (1 AI call)" else "Add Gemini Key in Settings",
                            fontFamily = SansFontFamily,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        if (summaries.isEmpty()) {
            HairlineCard(modifier = Modifier.fillMaxWidth(), shapeRadiusDp = 18) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(Icons.Rounded.Schedule, contentDescription = null, tint = colors.textTertiary, modifier = Modifier.size(22.dp))
                    Text(
                        text = "No digests saved yet",
                        color = colors.textPrimary,
                        fontFamily = SansFontFamily,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Hourly digests skip quiet hours automatically (0 API calls). Daily digests default to 9:00 PM IST.",
                        color = colors.textSecondary,
                        fontFamily = SansFontFamily,
                        fontSize = 12.sp
                    )
                }
            }
        } else {
            summaries.forEach { s ->
                HairlineCard(modifier = Modifier.fillMaxWidth(), shapeRadiusDp = 18) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${s.scope} • ${s.cameraFilter}",
                                color = colors.warmGold,
                                fontFamily = MonoFontFamily,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = s.modelUsed,
                                color = colors.textTertiary,
                                fontFamily = MonoFontFamily,
                                fontSize = 10.sp
                            )
                        }
                        Text(
                            text = "${ZoneAndCoordMapper.formatShortDateTimeIst(s.startMs)} → ${ZoneAndCoordMapper.formatShortDateTimeIst(s.endMs)}",
                            color = colors.textSecondary,
                            fontFamily = MonoFontFamily,
                            fontSize = 10.sp
                        )
                        Text(
                            text = s.summaryText,
                            color = colors.textPrimary,
                            fontFamily = SansFontFamily,
                            fontSize = 12.sp,
                            lineHeight = 18.sp
                        )
                    }
                }
            }
        }
    }
}

private fun computeRangeMs(idx: Int): Pair<Long, Long> {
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
