package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.HelpOutline
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.labs.LabModuleId
import com.example.core.labs.LabSubTestResult
import com.example.core.labs.LabTestStatus
import com.example.core.labs.LabsCatalog
import com.example.core.labs.LabsUiState
import com.example.core.labs.ManualPromptResponse
import com.example.core.labs.ManualPromptState
import com.example.core.labs.ManualPromptVerdict
import com.example.core.protocol.RdtAllowlist
import com.example.ui.components.HairlineCard
import com.example.ui.components.ProfileAvatarButton
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily
import com.example.ui.theme.WarmBlueAccent
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale

@Composable
fun LabsScreen(
    labsState: LabsUiState,
    rdtTestMessage: String?,
    cameras: List<com.example.core.protocol.CameraDeviceState> = emptyList(),
    getDecoderLadder: ((String) -> com.example.core.media.HevcDecoderLadder)? = null,
    onRegisterTextureView: (String, android.view.TextureView?) -> Unit = { _, _ -> },
    onStartRun: () -> Unit,
    onStopRun: () -> Unit,
    onToggleSubTest: (String) -> Unit,
    onToggleModuleAll: (LabModuleId, Boolean) -> Unit,
    onToggleModuleExpand: (LabModuleId) -> Unit,
    onSelectAllTests: (Boolean) -> Unit,
    onSetSoakDurationSec: (Int) -> Unit,
    onSubmitManualPrompt: (ManualPromptResponse) -> Unit,
    onToggleMuteChime: (Boolean) -> Unit = {},
    onCopyReport: () -> Unit,
    onShareReportTxt: () -> Unit,
    onTestRdtCommand: (Int) -> Unit,
    onOpenSettings: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val t = labsState.liveTelemetry

    val pulseScale: Float = if (labsState.isRunning) {
        val infinite = rememberInfiniteTransition(label = "labs_pulse")
        val animated by infinite.animateFloat(
            initialValue = 0.96f,
            targetValue = 1.07f,
            animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Reverse),
            label = "labs_pulse_scale"
        )
        animated
    } else {
        1f
    }
    val progressFraction by animateFloatAsState(
        targetValue = if (labsState.totalSteps > 0) {
            (labsState.currentStepIndex.toFloat() / labsState.totalSteps.toFloat()).coerceIn(0f, 1f)
        } else 0f,
        animationSpec = tween(260),
        label = "labs_progress_ring"
    )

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
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 12.dp,
                bottom = 112.dp + navBarBottom
            ),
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
                            text = "Labs",
                            color = colors.textPrimary,
                            fontFamily = SansFontFamily,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Streams & RDT Automated Suite • ${t.activeDecoder}",
                            color = colors.textSecondary,
                            fontFamily = MonoFontFamily,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    ProfileAvatarButton(onClick = onOpenSettings)
                }
            }

            // Launch Waterfall Mini-Bar (Phase 0 / Phase 1 timing + isolation_audit)
            item {
                LaunchWaterfallCard()
            }

            // Big Circular START / STOP Control + Export .ZIP Action
            item {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier.size(196.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(176.dp)
                                .graphicsLayer {
                                    val s = if (labsState.isRunning) pulseScale else 1f
                                    scaleX = s
                                    scaleY = s
                                }
                                .clip(CircleShape)
                                .background(
                                    (if (labsState.isRunning) colors.crimson else WarmBlueAccent)
                                        .copy(alpha = 0.14f)
                                )
                        )
                        if (labsState.isRunning) {
                            Canvas(modifier = Modifier.size(164.dp)) {
                                drawArc(
                                    color = colors.hairlineStrong,
                                    startAngle = -90f,
                                    sweepAngle = 360f,
                                    useCenter = false,
                                    style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round)
                                )
                                drawArc(
                                    color = colors.crimson,
                                    startAngle = -90f,
                                    sweepAngle = progressFraction * 360f,
                                    useCenter = false,
                                    style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round)
                                )
                            }
                        }
                        val canStart = labsState.selectedTestIds.isNotEmpty()
                        Box(
                            modifier = Modifier
                                .size(140.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.radialGradient(
                                        colors = if (labsState.isRunning) {
                                            listOf(Color(0xFFEF4444), colors.crimson)
                                        } else {
                                            listOf(Color(0xFF4299E1), WarmBlueAccent)
                                        }
                                    )
                                )
                                .border(2.dp, Color.White.copy(alpha = 0.30f), CircleShape)
                                .clickable(enabled = labsState.isRunning || canStart) {
                                    if (labsState.isRunning) onStopRun() else onStartRun()
                                }
                                .testTag("labs_start_test_button"),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Icon(
                                    imageVector = if (labsState.isRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                                    contentDescription = if (labsState.isRunning) "Stop test run" else "Start test run",
                                    tint = Color.White,
                                    modifier = Modifier.size(28.dp)
                                )
                                Text(
                                    text = if (labsState.isRunning) "STOP" else "START TEST",
                                    color = Color.White,
                                    fontFamily = SansFontFamily,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = if (labsState.isRunning) {
                                        "Step ${labsState.currentStepIndex}/${labsState.totalSteps}"
                                    } else {
                                        "${labsState.selectedTestIds.size} selected"
                                    },
                                    color = Color.White.copy(alpha = 0.88f),
                                    fontFamily = MonoFontFamily,
                                    fontSize = 10.sp
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = { onCopyReport() },
                            enabled = !labsState.isRunning && !labsState.isExporting && labsState.lastReport != null,
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("labs_copy_report_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = "Copy report",
                                tint = if (labsState.lastReport != null && !labsState.isRunning) colors.textPrimary else colors.textTertiary,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "Copy Report",
                                color = if (labsState.lastReport != null && !labsState.isRunning) colors.textPrimary else colors.textTertiary,
                                fontFamily = SansFontFamily,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        OutlinedButton(
                            onClick = { onShareReportTxt() },
                            enabled = !labsState.isRunning && !labsState.isExporting && labsState.lastReport != null,
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("labs_share_txt_btn")
                        ) {
                            if (labsState.isExporting) {
                                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.IosShare,
                                    contentDescription = "Share txt report",
                                    tint = if (labsState.lastReport != null && !labsState.isRunning) colors.textPrimary else colors.textTertiary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "Share .txt",
                                color = if (labsState.lastReport != null && !labsState.isRunning) colors.textPrimary else colors.textTertiary,
                                fontFamily = SansFontFamily,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        OutlinedButton(
                            onClick = { onToggleMuteChime(!labsState.muteChime) },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("labs_mute_chime_toggle")
                        ) {
                            Icon(
                                imageVector = if (labsState.muteChime) Icons.Rounded.NotificationsOff else Icons.Rounded.NotificationsActive,
                                contentDescription = if (labsState.muteChime) "Unmute manual queue chime" else "Mute manual queue chime",
                                tint = if (labsState.muteChime) colors.textTertiary else WarmBlueAccent,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (labsState.muteChime) "Chime Off" else "Chime On",
                                color = if (labsState.muteChime) colors.textSecondary else colors.textPrimary,
                                fontFamily = SansFontFamily,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        if (labsState.lastReport != null) {
                            val rep = labsState.lastReport
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(colors.surface)
                                    .border(1.dp, colors.hairline, RoundedCornerShape(999.dp))
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${rep.passCount}P",
                                    color = colors.emerald,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "${rep.failCount}F",
                                    color = if (rep.failCount > 0) colors.crimson else colors.textTertiary,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                if (rep.inconclusiveCount > 0) {
                                    Text(
                                        text = "${rep.inconclusiveCount}?",
                                        color = colors.amber,
                                        fontFamily = MonoFontFamily,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                Text(
                                    text = "${rep.skippedCount}S",
                                    color = colors.amber,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    if (labsState.exportFeedback != null) {
                        Text(
                            text = labsState.exportFeedback,
                            color = colors.textSecondary,
                            fontFamily = MonoFontFamily,
                            fontSize = 10.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }

            // 6-Tile Live Tabular-Mono Telemetry Grid
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LabMetricTile("CS2 RTT", if (t.cs2RttMs > 0) "${t.cs2RttMs} ms" else "--", Modifier.weight(1f))
                        val labKbPerSec = (t.bitrateKbps / 8f).coerceAtLeast(0f)
                        val labBitrateText = when {
                            labKbPerSec <= 0f -> "0 KB/s"
                            labKbPerSec < 10f -> "${"%.1f".format(Locale.US, labKbPerSec)} KB/s"
                            else -> "${"%.0f".format(Locale.US, labKbPerSec)} KB/s"
                        }
                        LabMetricTile("Bitrate", labBitrateText, Modifier.weight(1f))
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LabMetricTile(
                            "Frame Drop",
                            "${"%.2f".format(Locale.US, t.frameDropPct)}%",
                            Modifier.weight(1f),
                            valueColor = if (t.frameDropPct > 2f) colors.crimson else colors.textPrimary
                        )
                        LabMetricTile(
                            "UI Jank (90Hz)",
                            "${"%.1f".format(Locale.US, t.uiJankPct)}%",
                            Modifier.weight(1f),
                            valueColor = if (t.uiJankPct > 10f) colors.amber else colors.textPrimary
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LabMetricTile("App RAM", "${"%.0f".format(Locale.US, t.appRamPssMb)} MB", Modifier.weight(1f))
                        LabMetricTile(
                            "Thermal",
                            t.thermalStatus,
                            Modifier.weight(1f),
                            valueColor = when (t.thermalStatus) {
                                "SEVERE", "CRITICAL", "EMERGENCY", "SHUTDOWN" -> colors.crimson
                                "MODERATE", "LIGHT" -> colors.amber
                                else -> colors.emerald
                            }
                        )
                    }
                }
            }

            // Live Test Progress Card
            item {
                HairlineCard(shapeRadiusDp = 18, modifier = Modifier.fillMaxWidth()) {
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
                                text = if (labsState.isRunning) {
                                    "Step ${labsState.currentStepIndex} of ${labsState.totalSteps}"
                                } else {
                                    "Run Status"
                                },
                                color = colors.textPrimary,
                                fontFamily = SansFontFamily,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = formatElapsed(labsState.elapsedMs),
                                color = colors.textSecondary,
                                style = TextStyle(
                                    fontFamily = MonoFontFamily,
                                    fontSize = 11.sp,
                                    fontFeatureSettings = "tnum"
                                )
                            )
                        }
                        Text(
                            text = labsState.currentStatusLine,
                            color = colors.textSecondary,
                            fontFamily = MonoFontFamily,
                            fontSize = 11.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "FPS ${"%.1f".format(Locale.US, t.liveFps)} • IDRDrops=${t.idrGatePFrameDrops} • Green=${t.greenFrameDetections} • Err=${t.codecExceptions}",
                            color = colors.textTertiary,
                            style = TextStyle(
                                fontFamily = MonoFontFamily,
                                fontSize = 10.sp,
                                fontFeatureSettings = "tnum"
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        // Compact live TextureView strip during active Lab runs so M3.1/M6.1 decode & sample real pixels
                        if (labsState.isRunning && getDecoderLadder != null && cameras.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                cameras.take(2).forEach { cam ->
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(68.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(Color.Black)
                                    ) {
                                        com.example.ui.components.LiveCameraSurface(
                                            camera = cam,
                                            decoderLadder = getDecoderLadder(cam.id),
                                            showStatusOverlay = false,
                                            showDecoderBadge = false,
                                            onRegisterTextureView = { tv -> onRegisterTextureView(cam.id, tv) },
                                            modifier = Modifier.fillMaxSize()
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Inline Guided Manual Prompt Card
            item {
                AnimatedVisibility(
                    visible = labsState.manualPrompt != null,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    val prompt = labsState.manualPrompt ?: return@AnimatedVisibility
                    GuidedManualPromptCard(
                        prompt = prompt,
                        queueIndex = labsState.manualQueueIndex,
                        queueTotal = labsState.manualQueueTotal,
                        onRespond = onSubmitManualPrompt
                    )
                }
            }

            // Quick Selection + M3 Soak Duration Bar
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SmallPillButton("Select All", enabled = !labsState.isRunning) { onSelectAllTests(true) }
                    SmallPillButton("Clear", enabled = !labsState.isRunning) { onSelectAllTests(false) }
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "Soak:",
                        color = colors.textTertiary,
                        fontFamily = MonoFontFamily,
                        fontSize = 10.sp
                    )
                    listOf(15, 30, 60, 120).forEach { sec ->
                        val active = labsState.soakDurationSec == sec
                        Box(
                            modifier = Modifier
                                .height(48.dp)
                                .clickable(enabled = !labsState.isRunning) { onSetSoakDurationSec(sec) },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "${sec}s",
                                color = if (active) colors.onAccentPrimary else colors.textSecondary,
                                fontFamily = MonoFontFamily,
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

            // Modular & Submodular M1–M5 Cards
            items(
                items = LabModuleId.entries,
                key = { it.code },
                contentType = { "lab_module" }
            ) { moduleId ->
                val tests = remember(moduleId) { LabsCatalog.testsForModule(moduleId) }
                val selectedCount = tests.count { it.id in labsState.selectedTestIds }
                val allSelected = selectedCount == tests.size
                val expanded = moduleId in labsState.expandedModules
                val onToggleExpandMemo = remember(moduleId, onToggleModuleExpand) {
                    { onToggleModuleExpand(moduleId) }
                }
                val onToggleAllMemo = remember(moduleId, allSelected, onToggleModuleAll) {
                    { onToggleModuleAll(moduleId, !allSelected) }
                }
                LabModuleCard(
                    moduleId = moduleId,
                    tests = tests,
                    selectedTestIds = labsState.selectedTestIds,
                    results = labsState.resultsByTestId,
                    expanded = expanded,
                    allSelected = allSelected,
                    selectedCount = selectedCount,
                    controlsEnabled = !labsState.isRunning,
                    onToggleExpand = onToggleExpandMemo,
                    onToggleModuleAll = onToggleAllMemo,
                    onToggleSubTest = onToggleSubTest
                )
            }

            // Safety Allowlist Gate Verifier
            item {
                HairlineCard(shapeRadiusDp = 18, modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Camera Safety Gate",
                            color = colors.textPrimary,
                            fontFamily = SansFontFamily,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        OutlinedButton(
                            onClick = { onTestRdtCommand(RdtAllowlist.RDT_BLOCKED_COMMAND_11) },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("labs_verify_rdt11_blocked")
                        ) {
                            Icon(Icons.Rounded.Block, contentDescription = null, tint = colors.crimson, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "Verify RDT 11 Is Permanently Blocked",
                                color = colors.crimson,
                                fontFamily = SansFontFamily,
                                fontSize = 12.sp
                            )
                        }
                        if (rdtTestMessage != null) {
                            Text(
                                text = rdtTestMessage,
                                color = colors.textSecondary,
                                fontFamily = MonoFontFamily,
                                fontSize = 10.sp
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LabMetricTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = MiCamThemeTokens.colors.textPrimary
) {
    val colors = MiCamThemeTokens.colors
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surface)
            .border(1.dp, colors.hairline, RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = label,
            color = colors.textTertiary,
            fontFamily = SansFontFamily,
            fontSize = 10.sp,
            maxLines = 1
        )
        Text(
            text = value,
            color = valueColor,
            style = TextStyle(
                fontFamily = MonoFontFamily,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum"
            ),
            maxLines = 1
        )
    }
}

@Composable
private fun GuidedManualPromptCard(
    prompt: ManualPromptState,
    queueIndex: Int,
    queueTotal: Int,
    onRespond: (ManualPromptResponse) -> Unit
) {
    val colors = MiCamThemeTokens.colors
    var note by remember(prompt.testId) { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(colors.surface)
            .border(1.5.dp, WarmBlueAccent, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = if (queueTotal > 0) "MANUAL QUEUE $queueIndex/$queueTotal • ${prompt.testId}" else "MANUAL CHECK • ${prompt.testId}",
                color = WarmBlueAccent,
                fontFamily = MonoFontFamily,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Action required",
                color = colors.textTertiary,
                fontFamily = SansFontFamily,
                fontSize = 10.sp
            )
        }
        Text(
            text = prompt.title,
            color = colors.textPrimary,
            fontFamily = SansFontFamily,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = prompt.instruction,
            color = colors.textSecondary,
            fontFamily = SansFontFamily,
            fontSize = 12.sp
        )
        OutlinedTextField(
            value = note,
            onValueChange = { if (it.length <= 160) note = it },
            label = { Text("Optional short note", fontSize = 11.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { onRespond(ManualPromptResponse(ManualPromptVerdict.PASS, note.trim())) },
                colors = ButtonDefaults.buttonColors(containerColor = colors.emerald, contentColor = Color.White),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("labs_manual_pass_btn")
            ) {
                Text("PASS", fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
            Button(
                onClick = { onRespond(ManualPromptResponse(ManualPromptVerdict.FAIL, note.trim())) },
                colors = ButtonDefaults.buttonColors(containerColor = colors.crimson, contentColor = Color.White),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("labs_manual_fail_btn")
            ) {
                Text("FAIL", fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
            OutlinedButton(
                onClick = { onRespond(ManualPromptResponse(ManualPromptVerdict.SKIP, note.trim())) },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("labs_manual_skip_btn")
            ) {
                Text("SKIP", color = colors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun LabModuleCard(
    moduleId: LabModuleId,
    tests: List<com.example.core.labs.LabSubTestSpec>,
    selectedTestIds: Set<String>,
    results: Map<String, LabSubTestResult>,
    expanded: Boolean,
    allSelected: Boolean,
    selectedCount: Int,
    controlsEnabled: Boolean,
    onToggleExpand: () -> Unit,
    onToggleModuleAll: () -> Unit,
    onToggleSubTest: (String) -> Unit
) {
    val colors = MiCamThemeTokens.colors
    HairlineCard(shapeRadiusDp = 18, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpand)
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(
                    checked = allSelected,
                    onCheckedChange = { if (controlsEnabled) onToggleModuleAll() },
                    enabled = controlsEnabled,
                    colors = CheckboxDefaults.colors(checkedColor = WarmBlueAccent),
                    modifier = Modifier.testTag("labs_module_checkbox_${moduleId.code.lowercase()}")
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${moduleId.code} · ${moduleId.title}",
                        color = colors.textPrimary,
                        fontFamily = SansFontFamily,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "$selectedCount/${tests.size} selected • ${moduleId.subtitle}",
                        color = colors.textTertiary,
                        fontFamily = SansFontFamily,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "Collapse ${moduleId.code}" else "Expand ${moduleId.code}",
                    tint = colors.textSecondary,
                    modifier = Modifier.padding(end = 8.dp)
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    HorizontalDivider(color = colors.hairline)
                    tests.forEachIndexed { idx, spec ->
                        val checked = spec.id in selectedTestIds
                        val res = results[spec.id]
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = controlsEnabled) { onToggleSubTest(spec.id) }
                                .padding(start = 18.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { if (controlsEnabled) onToggleSubTest(spec.id) },
                                enabled = controlsEnabled,
                                colors = CheckboxDefaults.colors(checkedColor = WarmBlueAccent),
                                modifier = Modifier.testTag("labs_subtest_${spec.id.lowercase().replace('.', '_')}")
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = "${spec.id} ${spec.title}",
                                        color = colors.textPrimary,
                                        fontFamily = SansFontFamily,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    if (spec.isManualPrompt) {
                                        Text(
                                            text = "MANUAL",
                                            color = WarmBlueAccent,
                                            fontFamily = MonoFontFamily,
                                            fontSize = 8.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(WarmBlueAccent.copy(alpha = 0.14f))
                                                .padding(horizontal = 4.dp, vertical = 1.dp)
                                        )
                                    }
                                }
                                Text(
                                    text = if (res != null && res.summary.isNotBlank() && res.status != LabTestStatus.NOT_RUN) {
                                        res.summary
                                    } else {
                                        spec.description
                                    },
                                    color = if (res?.status == LabTestStatus.FAIL) colors.crimson else colors.textSecondary,
                                    fontFamily = if (res != null && res.status != LabTestStatus.NOT_RUN) MonoFontFamily else SansFontFamily,
                                    fontSize = 10.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(Modifier.width(6.dp))
                            StatusBadge(res?.status ?: LabTestStatus.NOT_RUN)
                        }
                        if (idx < tests.lastIndex) {
                            HorizontalDivider(color = colors.hairline.copy(alpha = 0.6f), modifier = Modifier.padding(start = 26.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(status: LabTestStatus) {
    val colors = MiCamThemeTokens.colors
    when (status) {
        LabTestStatus.RUNNING -> CircularProgressIndicator(
            strokeWidth = 2.dp,
            color = WarmBlueAccent,
            modifier = Modifier.size(16.dp)
        )
        LabTestStatus.PASS -> Icon(
            imageVector = Icons.Rounded.CheckCircle,
            contentDescription = "Passed",
            tint = colors.emerald,
            modifier = Modifier.size(18.dp)
        )
        LabTestStatus.FAIL -> Icon(
            imageVector = Icons.Rounded.ErrorOutline,
            contentDescription = "Failed",
            tint = colors.crimson,
            modifier = Modifier.size(18.dp)
        )
        LabTestStatus.INCONCLUSIVE -> Icon(
            imageVector = Icons.Rounded.HelpOutline,
            contentDescription = "Inconclusive",
            tint = colors.amber,
            modifier = Modifier.size(18.dp)
        )
        LabTestStatus.SKIPPED -> Text(
            text = "SKIP",
            color = colors.amber,
            fontFamily = MonoFontFamily,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold
        )
        LabTestStatus.NOT_RUN -> Text(
            text = "—",
            color = colors.textTertiary,
            fontFamily = MonoFontFamily,
            fontSize = 11.sp
        )
    }
}

@Composable
private fun SmallPillButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = MiCamThemeTokens.colors
    Box(
        modifier = Modifier
            .height(48.dp)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (enabled) colors.textPrimary else colors.textTertiary,
            fontFamily = SansFontFamily,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(colors.surface)
                .border(1.dp, colors.hairline, RoundedCornerShape(999.dp))
                .padding(horizontal = 12.dp, vertical = 7.dp)
        )
    }
}

private fun formatElapsed(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return "%02d:%02d".format(Locale.US, min, sec)
}

@Composable
private fun LaunchWaterfallCard() {
    val colors = MiCamThemeTokens.colors
    val wf by com.example.core.data.StartupPerfTracker.waterfallFlow.collectAsStateWithLifecycle()
    val cam = wf.cameras.values.firstOrNull()
    val appMs = wf.fastUiShellMs.coerceAtLeast(0L)
    val tinkMs = wf.tinkTicketsMs.coerceAtLeast(0L)
    val tcpMs = if (cam != null && cam.tcpMs >= 0L && cam.dialMs >= 0L) (cam.tcpMs - cam.dialMs).coerceAtLeast(0L) else 0L
    val missMs = if (cam != null && cam.miss101Ms >= 0L && cam.tcpMs >= 0L) (cam.miss101Ms - cam.tcpMs).coerceAtLeast(0L) else 0L
    val idrMs = if (cam != null && cam.firstIdrMs >= 0L && cam.tx102Ms >= 0L) (cam.firstIdrMs - cam.tx102Ms).coerceAtLeast(0L) else 0L
    val decMs = if (cam != null && cam.renderedMs >= 0L && cam.firstIdrMs >= 0L) (cam.renderedMs - cam.firstIdrMs).coerceAtLeast(0L) else 0L
    val totalMs = (appMs + tinkMs + tcpMs + missMs + idrMs + decMs).coerceAtLeast(1L)
    val auditOk = wf.isolationAudit.totalViolations == 0

    HairlineCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Launch Waterfall (${wf.source})",
                    color = colors.textPrimary,
                    fontFamily = SansFontFamily,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = if (auditOk) "ISOLATION OK" else "LEAKS: ${wf.isolationAudit.totalViolations}",
                    color = if (auditOk) colors.emerald else colors.amber,
                    fontFamily = MonoFontFamily,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background((if (auditOk) colors.emerald else colors.amber).copy(alpha = 0.14f))
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }

            // Segmented proportional bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.surfaceSubtle),
                horizontalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                val segments = listOf(
                    appMs to Color(0xFF38BDF8),
                    tinkMs to Color(0xFF818CF8),
                    tcpMs to Color(0xFF10B981),
                    missMs to Color(0xFFF59E0B),
                    idrMs to Color(0xFFEC4899),
                    decMs to Color(0xFF22C55E)
                )
                segments.forEach { (ms, tint) ->
                    val w = (ms.toFloat() / totalMs.toFloat()).coerceAtLeast(if (ms > 0L) 0.04f else 0.001f)
                    Box(
                        modifier = Modifier
                            .weight(w)
                            .height(8.dp)
                            .background(if (ms > 0L) tint else Color.Transparent)
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                WaterfallChip("App", appMs, Color(0xFF38BDF8))
                WaterfallChip("Tink", tinkMs, Color(0xFF818CF8))
                WaterfallChip("CS2+TCP", tcpMs, Color(0xFF10B981))
                WaterfallChip("MISS 101", missMs, Color(0xFFF59E0B))
                WaterfallChip("First IDR", idrMs, Color(0xFFEC4899))
                WaterfallChip("Decode", decMs, Color(0xFF22C55E))
            }

            Text(
                text = "Phase 1: ${wf.phase1OpenReason} @ ${if (wf.phase1OpenMs >= 0L) "${wf.phase1OpenMs}ms" else "--"} · " +
                    "dual360p=${if (wf.dualFirstFrameMs >= 0L) "${wf.dualFirstFrameMs}ms" else "--"}",
                color = colors.textSecondary,
                fontFamily = MonoFontFamily,
                fontSize = 10.sp
            )
        }
    }
}

@Composable
private fun WaterfallChip(label: String, ms: Long, dotColor: Color) {
    val colors = MiCamThemeTokens.colors
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(colors.surfaceSubtle)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Text(
            text = "$label ${if (ms > 0L) "${ms}ms" else "--"}",
            color = colors.textPrimary,
            fontFamily = MonoFontFamily,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

