package com.example.feature.surveillance

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Brightness2
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.core.data.datastore.MiCamPreferences
import com.example.core.data.db.SurveillanceEventEntity
import com.example.core.data.db.SurveillanceSummaryEntity
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.ConnectionState
import com.example.core.protocol.formatTitleCaseCameraName
import com.example.ui.components.HairlineCard
import com.example.ui.components.ProfileAvatarButton
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily

enum class WatchSubTab(val label: String) {
    EVENTS("Events"),
    SUMMARIES("Summaries"),
    ASK_AI("Ask AI")
}

@Composable
fun SurveillanceScreen(
    prefs: MiCamPreferences,
    cameras: List<CameraDeviceState>,
    engineStatus: SurveillanceEngineStatus,
    modelStatus: SurveillanceModelStatus,
    events: List<SurveillanceEventEntity>,
    summaries: List<SurveillanceSummaryEntity>,
    qaMessages: List<SurveillanceQaMessage>,
    redFlags: List<RedFlagFinding>,
    quotaSnapshot: GeminiQuotaGuard.QuotaSnapshot,
    isGeminiBusy: Boolean,
    feedbackMessage: String?,
    onStartWatch: () -> Unit,
    onStopWatch: () -> Unit,
    onDownloadModel: () -> Unit,
    onToggleShowBoxes: (Boolean) -> Unit,
    onTestAndSaveKey: (key: String, model: String) -> Unit,
    onRemoveKey: () -> Unit,
    onUpdatePrefs: ((MiCamPreferences) -> MiCamPreferences) -> Unit,
    onGenerateCustomSummary: (startMs: Long, endMs: Long, cameraFilter: String) -> Unit,
    onRefreshRedFlags: () -> Unit,
    onAskQuestion: (String) -> Unit,
    onAskAiVideo: (SurveillanceEventEntity) -> Unit,
    onOpenInTimeline: (cameraDid: String) -> Unit,
    onDeleteEvent: (SurveillanceEventEntity) -> Unit,
    onDismissFeedback: () -> Unit,
    onOpenProfileSettings: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    var activeSubTab by remember { mutableStateOf(WatchSubTab.EVENTS) }
    var showWatchSettings by remember { mutableStateOf(false) }
    var showNightWatchDim by remember { mutableStateOf(false) }

    LaunchedEffect(activeSubTab) {
        if (activeSubTab == WatchSubTab.ASK_AI) {
            onRefreshRedFlags()
        }
    }

    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .widthIn(max = 600.dp),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 112.dp + navBarBottom),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Watch",
                            color = colors.textPrimary,
                            fontFamily = SansFontFamily,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "On-device 360p surveillance • Free-Tier AI",
                            color = colors.textSecondary,
                            fontFamily = MonoFontFamily,
                            fontSize = 10.sp
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { showNightWatchDim = true },
                            modifier = Modifier.testTag("watch_night_dim_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Brightness2,
                                contentDescription = stringResource(R.string.cd_night_watch_dim),
                                tint = colors.textPrimary
                            )
                        }
                        IconButton(
                            onClick = { showWatchSettings = true },
                            modifier = Modifier.testTag("watch_settings_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Settings,
                                contentDescription = stringResource(R.string.cd_watch_settings),
                                tint = colors.textPrimary
                            )
                        }
                        ProfileAvatarButton(onClick = onOpenProfileSettings)
                    }
                }
            }

            // Inline Feedback Banner
            if (!feedbackMessage.isNullOrBlank()) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surface)
                            .border(1.dp, colors.hairlineStrong, RoundedCornerShape(12.dp))
                            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = feedbackMessage,
                            color = colors.textPrimary,
                            fontFamily = MonoFontFamily,
                            fontSize = 11.sp,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = onDismissFeedback) {
                            Icon(Icons.Rounded.Close, contentDescription = "Dismiss", tint = colors.textSecondary, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }

            // Top Hero Card: Active Status + Live Camera Chips + AI Quota Pill + Start/Stop
            item {
                HairlineCard(modifier = Modifier.fillMaxWidth(), shapeRadiusDp = 20) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(if (engineStatus.isRunning) colors.emerald else colors.textTertiary)
                                )
                                Text(
                                    text = if (engineStatus.isRunning) "WATCHING" else "STANDBY",
                                    color = if (engineStatus.isRunning) colors.emerald else colors.textSecondary,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (quotaSnapshot.rateLimitedMessage != null) colors.amberContainer else colors.surfaceSubtle)
                                    .border(1.dp, colors.hairline, RoundedCornerShape(999.dp))
                                    .clickable { showWatchSettings = true }
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                                    .testTag("watch_ai_quota_pill"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = colors.warmGold, modifier = Modifier.size(12.dp))
                                Text(
                                    text = "AI ${quotaSnapshot.usedToday} / ${quotaSnapshot.dailyCap} today · Free Tier",
                                    color = if (quotaSnapshot.rateLimitedMessage != null) colors.amber else colors.textPrimary,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }

                        Text(
                            text = engineStatus.statusText,
                            color = colors.textSecondary,
                            fontFamily = SansFontFamily,
                            fontSize = 12.sp
                        )

                        // Camera chips + telemetry
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val list = cameras.ifEmpty { emptyList() }
                            list.take(2).forEach { cam ->
                                val isGround = cam.id.lowercase().contains("ground")
                                val enabled = if (isGround) prefs.survGroundEnabled else prefs.survMainEnabled
                                val motionPct = if (isGround) engineStatus.groundMotionPct else engineStatus.mainMotionPct
                                val isLive = cam.connectionState == ConnectionState.LIVE
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(colors.surfaceSubtle)
                                        .border(1.dp, if (enabled && isLive) colors.emerald.copy(alpha = 0.4f) else colors.hairline, RoundedCornerShape(12.dp))
                                        .clickable {
                                            onUpdatePrefs {
                                                if (isGround) it.copy(survGroundEnabled = !it.survGroundEnabled)
                                                else it.copy(survMainEnabled = !it.survMainEnabled)
                                            }
                                        }
                                        .padding(horizontal = 10.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column {
                                        Text(
                                            text = formatTitleCaseCameraName(cam.displayName),
                                            color = colors.textPrimary,
                                            fontFamily = SansFontFamily,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Text(
                                            text = if (!enabled) "OFF" else if (isLive) "Motion ${"%.1f".format(motionPct)}%" else "Offline",
                                            color = if (!enabled) colors.textTertiary else colors.textSecondary,
                                            fontFamily = MonoFontFamily,
                                            fontSize = 10.sp
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(if (enabled && isLive) colors.emerald else colors.textTertiary.copy(alpha = 0.4f))
                                    )
                                }
                            }
                        }

                        if (engineStatus.avgInferenceMs > 0L) {
                            Text(
                                text = "MediaPipe ${engineStatus.avgInferenceMs}ms avg • ${engineStatus.totalObjectEvents} objects • ${engineStatus.totalCrossCamLinks} cross-cam • Resets ${quotaSnapshot.nextResetIstLabel}",
                                color = colors.textTertiary,
                                fontFamily = MonoFontFamily,
                                fontSize = 10.sp
                            )
                        }

                        Button(
                            onClick = if (engineStatus.isRunning) onStopWatch else onStartWatch,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (engineStatus.isRunning) colors.crimson else colors.accentPrimary,
                                contentColor = if (engineStatus.isRunning) Color.White else colors.onAccentPrimary
                            ),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("watch_start_stop_btn")
                        ) {
                            Icon(
                                imageVector = if (engineStatus.isRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (engineStatus.isRunning) "Stop Watch" else "Start Watch (360p)",
                                fontFamily = SansFontFamily,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }

            // EfficientDet-Lite0 model download card if not installed
            if (modelStatus.state != SurveillanceModelState.READY) {
                item {
                    HairlineCard(modifier = Modifier.fillMaxWidth(), shapeRadiusDp = 16) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "On-Device Object Model (EfficientDet-Lite0)",
                                        color = colors.textPrimary,
                                        fontFamily = SansFontFamily,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = modelStatus.errorMessage ?: modelStatus.sourceLabel,
                                        color = if (modelStatus.state == SurveillanceModelState.ERROR) colors.crimson else colors.textSecondary,
                                        fontFamily = MonoFontFamily,
                                        fontSize = 10.sp
                                    )
                                }
                                Button(
                                    onClick = onDownloadModel,
                                    enabled = modelStatus.state != SurveillanceModelState.DOWNLOADING,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.testTag("watch_download_model_btn")
                                ) {
                                    Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        if (modelStatus.state == SurveillanceModelState.DOWNLOADING) "${modelStatus.progressPct}%" else "Get 4.6MB",
                                        fontSize = 11.sp
                                    )
                                }
                            }
                            if (modelStatus.state == SurveillanceModelState.DOWNLOADING) {
                                LinearProgressIndicator(
                                    progress = { modelStatus.progressPct / 100f },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
            }

            // Segmented Sub-View Pill: Events | Summaries | Ask AI
            item {
                val tabs = WatchSubTab.entries
                val activeIdx = tabs.indexOf(activeSubTab).coerceAtLeast(0)
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.surfaceSubtle)
                        .border(1.dp, colors.hairline, RoundedCornerShape(12.dp))
                        .padding(4.dp)
                ) {
                    val gap = 4.dp
                    val segW = (maxWidth - gap * (tabs.size - 1)) / tabs.size
                    val offset by animateDpAsState(
                        targetValue = (segW + gap) * activeIdx,
                        animationSpec = spring(dampingRatio = 0.85f, stiffness = 520f),
                        label = "watch_subtab_offset"
                    )
                    Box(
                        modifier = Modifier
                            .offset(x = offset)
                            .width(segW)
                            .height(44.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(colors.accentPrimary)
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                        tabs.forEach { tab ->
                            val selected = tab == activeSubTab
                            val fg by animateColorAsState(
                                targetValue = if (selected) colors.onAccentPrimary else colors.textSecondary,
                                animationSpec = tween(150, easing = FastOutSlowInEasing),
                                label = "watch_subtab_fg"
                            )
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .clickable { activeSubTab = tab }
                                    .testTag("watch_subtab_${tab.name.lowercase()}"),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = tab.label,
                                    color = fg,
                                    fontFamily = SansFontFamily,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }

            // Active sub-view content
            item {
                when (activeSubTab) {
                    WatchSubTab.EVENTS -> SurveillanceEventsContent(
                        events = events,
                        cameras = cameras,
                        showBoxes = prefs.survShowBoxes,
                        isGeminiBusy = isGeminiBusy,
                        onToggleShowBoxes = { v -> onUpdatePrefs { it.copy(survShowBoxes = v) } },
                        onAskAiVideo = onAskAiVideo,
                        onOpenInTimeline = onOpenInTimeline,
                        onDeleteEvent = onDeleteEvent
                    )
                    WatchSubTab.SUMMARIES -> SurveillanceSummariesContent(
                        summaries = summaries,
                        isBusy = isGeminiBusy,
                        hasApiKey = prefs.geminiApiKey.isNotBlank(),
                        onGenerateCustomSummary = onGenerateCustomSummary,
                        onOpenSettings = { showWatchSettings = true }
                    )
                    WatchSubTab.ASK_AI -> SurveillanceAskAiContent(
                        messages = qaMessages,
                        redFlags = redFlags,
                        isBusy = isGeminiBusy,
                        hasApiKey = prefs.geminiApiKey.isNotBlank(),
                        onAskQuestion = onAskQuestion
                    )
                }
            }
        }

        NightWatchDimOverlay(
            visible = showNightWatchDim,
            isRunning = engineStatus.isRunning,
            activeCameraCount = engineStatus.activeCameraCount,
            eventCount = events.size,
            onDismiss = { showNightWatchDim = false }
        )
    }

    SurveillanceSettingsSheet(
        visible = showWatchSettings,
        prefs = prefs,
        isGeminiBusy = isGeminiBusy,
        onDismiss = { showWatchSettings = false },
        onTestAndSaveKey = onTestAndSaveKey,
        onRemoveKey = onRemoveKey,
        onUpdatePrefs = onUpdatePrefs
    )
}
