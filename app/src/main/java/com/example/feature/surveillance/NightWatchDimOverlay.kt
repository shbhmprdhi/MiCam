package com.example.feature.surveillance

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.MonoFontFamily
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Ultra-dim OLED Night-Watch screen overlay (`#000000` background) to prevent burn-in
 * and save power while keeping active 360p surveillance running in the foreground.
 */
@Composable
fun NightWatchDimOverlay(
    visible: Boolean,
    isRunning: Boolean,
    activeCameraCount: Int,
    eventCount: Int,
    onDismiss: () -> Unit
) {
    if (!visible) return
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(visible) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(15_000L)
        }
    }
    val timeText = remember(nowMs) {
        SimpleDateFormat("HH:mm", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        }.format(Date(nowMs))
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            )
            .testTag("night_watch_dim_overlay"),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(24.dp)
        ) {
            Text(
                text = timeText,
                color = Color(0xFF4A4A52),
                fontFamily = MonoFontFamily,
                fontSize = 48.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = if (isRunning) "WATCH ACTIVE • $activeCameraCount CAM(S) • $eventCount EVENTS" else "WATCH PAUSED",
                color = Color(0xFF3A5A46),
                fontFamily = MonoFontFamily,
                fontSize = 11.sp,
                letterSpacing = 1.sp
            )
            Text(
                text = "Tap anywhere to wake display",
                color = Color(0xFF2E2E34),
                fontFamily = MonoFontFamily,
                fontSize = 10.sp
            )
        }
    }
}
