package com.example.feature.surveillance

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.components.HairlineCard
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily

@Composable
fun SurveillanceAskAiContent(
    messages: List<SurveillanceQaMessage>,
    redFlags: List<RedFlagFinding>,
    isBusy: Boolean,
    hasApiKey: Boolean,
    onAskQuestion: (String) -> Unit
) {
    val colors = MiCamThemeTokens.colors
    var prompt by remember { mutableStateOf("") }
    val quickPrompts = listOf(
        "Anything suspicious?",
        "When did people arrive today?",
        "Show pet or vehicle activity"
    )

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Deterministic local red-flag panel (0 API calls)
        HairlineCard(modifier = Modifier.fillMaxWidth(), shapeRadiusDp = 18) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = if (redFlags.isEmpty()) colors.emerald else colors.amber,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = if (redFlags.isEmpty()) {
                            "Local Red Flags: All Clear (24h)"
                        } else {
                            "Local Red Flags: ${redFlags.size} found (24h)"
                        },
                        color = colors.textPrimary,
                        fontFamily = SansFontFamily,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                if (redFlags.isEmpty()) {
                    Text(
                        text = "Checked locally (0 API calls): no late-night person (23:00–05:00), loitering >60s, cross-cam links, or SD gaps >90s.",
                        color = colors.textSecondary,
                        fontFamily = SansFontFamily,
                        fontSize = 11.sp
                    )
                } else {
                    redFlags.take(5).forEach { flag ->
                        Text(
                            text = "• ${flag.title}: ${flag.detail}",
                            color = colors.textSecondary,
                            fontFamily = MonoFontFamily,
                            fontSize = 10.sp
                        )
                    }
                }
            }
        }

        // Quick prompt chips
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            quickPrompts.forEach { q ->
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.surface)
                        .border(1.dp, colors.hairline, RoundedCornerShape(999.dp))
                        .clickable(enabled = !isBusy) { onAskQuestion(q) }
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = q,
                        color = colors.textPrimary,
                        fontFamily = SansFontFamily,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }

        // Chat transcript
        messages.forEach { msg ->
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
                        .border(
                            1.dp,
                            if (msg.isUser) Color.Transparent else colors.hairline,
                            RoundedCornerShape(14.dp)
                        )
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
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
                            text = "Cited ${msg.citedEventIds.size} local event(s)",
                            color = colors.textTertiary,
                            fontFamily = MonoFontFamily,
                            fontSize = 9.sp
                        )
                    }
                }
            }
        }

        // Input row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                placeholder = {
                    Text(
                        text = if (hasApiKey) "Ask about recordings (read-only tools)…" else "Ask for local red flags…",
                        fontSize = 12.sp
                    )
                },
                singleLine = true,
                modifier = Modifier
                    .weight(1f)
                    .testTag("watch_qa_input")
            )
            IconButton(
                enabled = !isBusy && prompt.isNotBlank(),
                onClick = {
                    val q = prompt
                    prompt = ""
                    onAskQuestion(q)
                },
                modifier = Modifier.testTag("watch_qa_send_btn")
            ) {
                if (isBusy) {
                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                } else {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Send,
                        contentDescription = "Ask surveillance AI",
                        tint = if (prompt.isNotBlank()) colors.textPrimary else colors.textTertiary
                    )
                }
            }
        }
    }
}
