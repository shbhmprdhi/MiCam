package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Campaign
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.data.datastore.MiCamPreferences
import com.example.core.data.db.SurveillanceEventEntity
import com.example.core.data.db.SurveillanceSummaryEntity
import com.example.core.media.HevcDecoderLadder
import com.example.core.media.MediaPipelineStatus
import com.example.core.media.PttPipelineState
import com.example.core.protocol.BurglarAlarmState
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.ConnectionState
import com.example.core.protocol.MiioSpecProperty
import com.example.core.protocol.StreamQuality
import com.example.core.protocol.formatTitleCaseCameraName
import com.example.core.stream.AlarmPreset
import com.example.feature.surveillance.GeminiQuotaGuard
import com.example.feature.surveillance.LiveOverlayState
import com.example.feature.surveillance.NightWatchDimOverlay
import com.example.feature.surveillance.RedFlagFinding
import com.example.feature.surveillance.SurveillanceModelStatus
import com.example.feature.surveillance.SurveillanceQaMessage
import com.example.feature.surveillance.SurveillanceSettingsSheet
import com.example.feature.surveillance.VerboseDecisionEntry
import com.example.ui.components.HairlineCard
import com.example.ui.components.LiveCameraSurface
import com.example.ui.components.LiveStatusPill
import com.example.ui.components.VideoScaleMode
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily
import com.example.ui.theme.WarmBlueAccent
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

private val ControlTabs = listOf("Control", "Detect", "Ask AI")

@Composable
fun CameraControlScreen(
    camera: CameraDeviceState?,
    allCameras: List<CameraDeviceState> = emptyList(),
    initialTab: Int = 0,
    prefs: MiCamPreferences = MiCamPreferences(),
    decoderLadder: HevcDecoderLadder?,
    miioProperties: List<MiioSpecProperty>,
    mediaStatus: MediaPipelineStatus,
    alarmState: BurglarAlarmState = BurglarAlarmState(),
    alarmPreset: AlarmPreset = AlarmPreset.KLAXON_HILO,
    customAlarmFileName: String = "",
    customAlarmDurationSec: Float = 0f,
    pttTapToTalk: Boolean = false,
    watchIsRunning: Boolean = false,
    modelStatus: SurveillanceModelStatus = SurveillanceModelStatus(),
    liveOverlaysFlow: StateFlow<Map<String, LiveOverlayState>> = remember { MutableStateFlow(emptyMap()) },
    verboseLogsFlow: StateFlow<List<VerboseDecisionEntry>> = remember { MutableStateFlow(emptyList()) },
    surveillanceEvents: List<SurveillanceEventEntity> = emptyList(),
    surveillanceSummaries: List<SurveillanceSummaryEntity> = emptyList(),
    qaMessages: List<SurveillanceQaMessage> = emptyList(),
    redFlags: List<RedFlagFinding> = emptyList(),
    quotaSnapshot: GeminiQuotaGuard.QuotaSnapshot = GeminiQuotaGuard.QuotaSnapshot(
        windowKey = "",
        usedToday = 0,
        dailyCap = 20,
        remainingToday = 20,
        nextResetIstLabel = "1:30 PM IST",
        rateLimitedMessage = null,
        cooldownRemainingSec = 0
    ),
    isGeminiBusy: Boolean = false,
    surveillanceFeedback: String? = null,
    onSetPttTapToTalk: (Boolean) -> Unit = {},
    onLoadProperties: (String) -> Unit,
    onToggleMute: (String) -> Unit,
    onToggleQuality: (String) -> Unit = {},
    onToggleTransport: (String) -> Unit,
    onRetryCamera: (String) -> Unit,
    onSendPtz: (String, Int, Int) -> Unit,
    onSendPtzHoldStep: suspend (String, Int, Int) -> Triple<Int?, Int?, Int?>? = { _, _, _ -> null },
    onTogglePtt: (Boolean, String) -> Unit,
    onTriggerAlarm: (String, Int) -> Unit = { _, _ -> },
    onStopAlarm: (String) -> Unit = {},
    onSetAlarmPreset: (AlarmPreset) -> Unit = {},
    onImportCustomAlarmTone: (Uri, (Result<String>) -> Unit) -> Unit = { _, _ -> },
    onPreviewAlarm: (AlarmPreset) -> Unit = {},
    onStopAlarmPreview: () -> Unit = {},
    onRemoveCustomAlarmTone: () -> Unit = {},
    onRegisterTextureView: (String, TextureView?) -> Unit = { _, _ -> },
    onSwitchCamera: (String) -> Unit = {},
    onEnterPip: (CameraDeviceState) -> Unit = {},
    onSetForegroundLiveAi: (String?, Boolean) -> Unit = { _, _ -> },
    onClearVerboseLogs: () -> Unit = {},
    onSelectModel: (String) -> Unit = {},
    onDownloadModel: (String) -> Unit = {},
    onToggleShowBoxes: (Boolean) -> Unit = {},
    onTestAndSaveKey: (String, String) -> Unit = { _, _ -> },
    onRemoveKey: () -> Unit = {},
    onUpdateSurvPrefs: ((MiCamPreferences) -> MiCamPreferences) -> Unit = {},
    onGenerateCustomSummary: (Long, Long, String) -> Unit = { _, _, _ -> },
    onRefreshRedFlags: () -> Unit = {},
    onAskQuestion: (String) -> Unit = {},
    onAskAiVideo: (SurveillanceEventEntity) -> Unit = {},
    onDeleteEvent: (SurveillanceEventEntity) -> Unit = {},
    onDismissFeedback: () -> Unit = {},
    onOpenTimelineForCamera: (String) -> Unit = {},
    onOpenQuickView2K: (String) -> Unit,
    onBack: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current

    var selectedTab by rememberSaveable { mutableIntStateOf(initialTab.coerceIn(0, 2)) }
    var bothCamerasScope by rememberSaveable { mutableStateOf(false) }
    var liveAiEnabled by rememberSaveable { mutableStateOf(initialTab == 1) }
    var verboseEnabled by rememberSaveable { mutableStateOf(false) }
    var showSettingsSheet by remember { mutableStateOf(false) }
    var showNightDim by remember { mutableStateOf(false) }
    var miotExpanded by remember { mutableStateOf(false) }

    var ptzFeedback by remember { mutableStateOf("Ready • 0x112 → 0x113") }
    var scaleMode by remember { mutableStateOf(VideoScaleMode.FIT) }
    var showAlarmPicker by remember { mutableStateOf(false) }
    var pttPermMessage by remember { mutableStateOf<String?>(null) }
    var customToneFeedback by remember { mutableStateOf<String?>(null) }
    var customToneIsError by remember { mutableStateOf(false) }
    var isImportingTone by remember { mutableStateOf(false) }

    val customAudioPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        isImportingTone = true
        customToneFeedback = "Converting to 8 kHz PCMA8…"
        customToneIsError = false
        onImportCustomAlarmTone(uri) { result ->
            isImportingTone = false
            result.onSuccess { msg ->
                customToneFeedback = msg
                customToneIsError = false
            }.onFailure { err ->
                customToneFeedback = err.message ?: "Could not decode audio file."
                customToneIsError = true
            }
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            pttPermMessage = null
            if (pttTapToTalk && camera != null) {
                onTogglePtt(true, camera.id)
            }
        } else {
            pttPermMessage = "Microphone permission denied"
        }
    }

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    // Drive adaptive foreground Live AI (~4 fps 320x180 CONFLATED) cleanly while screen is visible
    LaunchedEffect(camera?.id, liveAiEnabled) {
        if (camera != null && liveAiEnabled) {
            onSetForegroundLiveAi(camera.id, true)
        } else {
            onSetForegroundLiveAi(null, false)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            onStopAlarmPreview()
            onSetForegroundLiveAi(null, false)
        }
    }

    LaunchedEffect(camera?.id) {
        camera?.let { onLoadProperties(it.id) }
    }

    LaunchedEffect(selectedTab) {
        if (selectedTab == 2) onRefreshRedFlags()
    }

    BackHandler {
        when {
            showNightDim -> showNightDim = false
            showSettingsSheet -> showSettingsSheet = false
            else -> onBack()
        }
    }

    if (camera == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.canvas),
            contentAlignment = Alignment.Center
        ) {
            Text("Camera not found", color = colors.textSecondary)
        }
        return
    }

    val otherCamera = remember(allCameras, camera.id) {
        allCameras.firstOrNull { it.id != camera.id }
    }
    val titleName = remember(camera.displayName) { formatTitleCaseCameraName(camera.displayName) }

    // Collect video aspect only from decoder state for accurate Fit bounding-box rect mapping
    val decoderState = decoderLadder?.state?.collectAsStateWithLifecycle()?.value
    val videoW = if ((decoderState?.videoWidth ?: 0) > 0) decoderState!!.videoWidth else 16
    val videoH = if ((decoderState?.videoHeight ?: 0) > 0) decoderState!!.videoHeight else 9

    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val collapseViewportForIme = selectedTab == 2 && imeBottomPx > 0

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars)
                .widthIn(max = 600.dp)
        ) {
            // 1. Sticky Compact Header (~52 dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("control_back_button")
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.cd_back), tint = colors.textPrimary)
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = titleName,
                            color = colors.textPrimary,
                            fontFamily = SansFontFamily,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${camera.model} · FW ${camera.firmware}",
                            color = colors.textTertiary,
                            fontFamily = MonoFontFamily,
                            fontSize = 9.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (otherCamera != null) {
                        val otherLabel = formatTitleCaseCameraName(otherCamera.displayName).substringBefore(" ")
                        Box(
                            modifier = Modifier
                                .height(48.dp)
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSwitchCamera(otherCamera.id)
                                }
                                .testTag("control_switch_camera_pill"),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(colors.surfaceSubtle)
                                    .border(1.dp, colors.hairlineStrong, RoundedCornerShape(999.dp))
                                    .padding(horizontal = 8.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(Icons.Rounded.SwapHoriz, contentDescription = "Switch camera", tint = colors.textPrimary, modifier = Modifier.size(12.dp))
                                Text(
                                    text = otherLabel,
                                    color = colors.textPrimary,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                    LiveStatusPill(state = camera.connectionState)
                    IconButton(
                        onClick = { showSettingsSheet = true },
                        modifier = Modifier.testTag("control_ai_settings_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = "Surveillance & AI Settings",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            // 2. Pinned 16:9 Live Viewport (smoothly collapses to ~104 dp strip when IME opens in Ask AI)
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
            ) {
                val targetHeight = if (collapseViewportForIme) 104.dp else (maxWidth * 9f / 16f)
                val animatedViewportHeight by animateDpAsState(
                    targetValue = targetHeight,
                    animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
                    label = "viewport_ime_collapse"
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(animatedViewportHeight)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black)
                        .border(1.dp, colors.hairlineStrong, RoundedCornerShape(16.dp))
                ) {
                    if (decoderLadder != null) {
                        LiveCameraSurface(
                            camera = camera,
                            decoderLadder = decoderLadder,
                            onRetry = { onRetryCamera(camera.id) },
                            scaleMode = scaleMode,
                            onRegisterTextureView = { tv -> onRegisterTextureView(camera.id, tv) },
                            modifier = Modifier.fillMaxSize()
                        )
                    }

                    // Leaf Canvas Overlay — reads liveOverlaysFlow strictly inside this composable
                    LiveDetectionOverlayCanvas(
                        cameraId = camera.id,
                        videoWidth = videoW,
                        videoHeight = videoH,
                        scaleMode = scaleMode,
                        showBoxes = prefs.survShowBoxes && (liveAiEnabled || watchIsRunning),
                        verboseEnabled = verboseEnabled,
                        liveOverlaysFlow = liveOverlaysFlow,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            // 3. Single-Row Action Dock (directly below viewport, unobstructed)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Left cluster: Mute | SD/2K | TCP
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    IconButton(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onToggleMute(camera.id)
                        }
                    ) {
                        Icon(
                            if (camera.isMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                            stringResource(R.string.cd_mute_toggle),
                            tint = colors.textPrimary,
                            modifier = Modifier.size(19.dp)
                        )
                    }

                    val is2K = camera.activeQuality == StreamQuality.UHD_2K
                    Box(
                        modifier = Modifier
                            .height(48.dp)
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onToggleQuality(camera.id)
                            }
                            .testTag("control_quality_toggle"),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(colors.surfaceSubtle)
                                .border(1.dp, colors.hairlineStrong, RoundedCornerShape(999.dp))
                                .padding(3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = "360p",
                                color = if (!is2K) colors.onAccentPrimary else colors.textSecondary,
                                fontFamily = MonoFontFamily,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (!is2K) colors.accentPrimary else Color.Transparent)
                                    .padding(horizontal = 7.dp, vertical = 3.dp)
                            )
                            Text(
                                text = "2K",
                                color = if (is2K) colors.onAccentPrimary else colors.textSecondary,
                                fontFamily = MonoFontFamily,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (is2K) colors.accentPrimary else Color.Transparent)
                                    .padding(horizontal = 7.dp, vertical = 3.dp)
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .height(48.dp)
                            .clickable { onToggleTransport(camera.id) }
                            .padding(horizontal = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (camera.transportMode.label.contains("TCP")) "TCP" else "UDP",
                            color = colors.textSecondary,
                            fontFamily = MonoFontFamily,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(colors.surfaceSubtle)
                                .border(1.dp, colors.hairline, RoundedCornerShape(999.dp))
                                .padding(horizontal = 7.dp, vertical = 4.dp)
                        )
                    }
                }

                // Right cluster: Live AI | Verbose | PiP | Fullscreen
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(0.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .height(48.dp)
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                liveAiEnabled = !liveAiEnabled
                            }
                            .testTag("control_live_ai_toggle"),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(if (liveAiEnabled) colors.emeraldContainer else colors.surfaceSubtle)
                                .border(
                                    1.dp,
                                    if (liveAiEnabled) colors.emerald.copy(alpha = 0.5f) else colors.hairlineStrong,
                                    RoundedCornerShape(999.dp)
                                )
                                .padding(horizontal = 7.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Radar,
                                contentDescription = "Toggle Live AI detection",
                                tint = if (liveAiEnabled) colors.emerald else colors.textSecondary,
                                modifier = Modifier.size(12.dp)
                            )
                            Text(
                                text = "Live AI",
                                color = if (liveAiEnabled) colors.emerald else colors.textPrimary,
                                fontFamily = MonoFontFamily,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .height(48.dp)
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                verboseEnabled = !verboseEnabled
                            }
                            .padding(start = 3.dp)
                            .testTag("control_verbose_toggle"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Vrb",
                            color = if (verboseEnabled) colors.warmGold else colors.textSecondary,
                            fontFamily = MonoFontFamily,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(if (verboseEnabled) colors.amberContainer else colors.surfaceSubtle)
                                .border(
                                    1.dp,
                                    if (verboseEnabled) colors.warmGold.copy(alpha = 0.5f) else colors.hairlineStrong,
                                    RoundedCornerShape(999.dp)
                                )
                                .padding(horizontal = 7.dp, vertical = 4.dp)
                        )
                    }

                    IconButton(
                        onClick = { onEnterPip(camera) },
                        modifier = Modifier.testTag("control_pip_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PictureInPictureAlt,
                            contentDescription = stringResource(R.string.cd_enter_pip),
                            tint = colors.textPrimary,
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    IconButton(
                        onClick = { onOpenQuickView2K(camera.id) },
                        modifier = Modifier.testTag("control_fullscreen_button")
                    ) {
                        Icon(
                            Icons.Rounded.Fullscreen,
                            stringResource(R.string.cd_expand_view),
                            tint = colors.textPrimary,
                            modifier = Modifier.size(21.dp)
                        )
                    }
                }
            }

            // 4. 3 Segmented Tabs (Control | Detect | Ask AI)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.surfaceSubtle)
                    .border(1.dp, colors.hairline, RoundedCornerShape(14.dp))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                ControlTabs.forEachIndexed { idx, label ->
                    val active = idx == selectedTab
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(if (active) colors.accentPrimary else Color.Transparent)
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                selectedTab = idx
                                if (idx == 1 && !liveAiEnabled) {
                                    liveAiEnabled = true
                                }
                            }
                            .testTag("control_tab_${label.lowercase().replace(" ", "_")}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            color = if (active) colors.onAccentPrimary else colors.textSecondary,
                            fontFamily = SansFontFamily,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }
            }

            // Tab Body
            when (selectedTab) {
                0 -> {
                    ControlTabContent(
                        camera = camera,
                        titleName = titleName,
                        ptzFeedback = ptzFeedback,
                        onUpdatePtzFeedback = { ptzFeedback = it },
                        miioProperties = miioProperties,
                        miotExpanded = miotExpanded,
                        onToggleMiotExpanded = { miotExpanded = !miotExpanded },
                        mediaStatus = mediaStatus,
                        alarmState = alarmState,
                        alarmPreset = alarmPreset,
                        customAlarmFileName = customAlarmFileName,
                        customAlarmDurationSec = customAlarmDurationSec,
                        pttTapToTalk = pttTapToTalk,
                        showAlarmPicker = showAlarmPicker,
                        onToggleAlarmPicker = { showAlarmPicker = !showAlarmPicker },
                        onDismissAlarmPicker = { showAlarmPicker = false },
                        pttPermMessage = pttPermMessage,
                        customToneFeedback = customToneFeedback,
                        customToneIsError = customToneIsError,
                        isImportingTone = isImportingTone,
                        onClearCustomFeedback = {
                            customToneFeedback = null
                            customToneIsError = false
                        },
                        onCustomFeedback = { msg, err ->
                            customToneFeedback = msg
                            customToneIsError = err
                        },
                        onPickCustomAudio = { customAudioPicker.launch(arrayOf("audio/*")) },
                        onRequestMicAndStart = {
                            if (hasMicPermission()) {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onTogglePtt(!mediaStatus.pttActive, camera.id)
                            } else {
                                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        },
                        onHasMicPermission = ::hasMicPermission,
                        onRequestMicOnly = { micPermLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                        onSendPtz = onSendPtz,
                        onSendPtzHoldStep = onSendPtzHoldStep,
                        onTogglePtt = onTogglePtt,
                        onTriggerAlarm = onTriggerAlarm,
                        onStopAlarm = onStopAlarm,
                        onSetAlarmPreset = onSetAlarmPreset,
                        onPreviewAlarm = onPreviewAlarm,
                        onStopAlarmPreview = onStopAlarmPreview,
                        onRemoveCustomAlarmTone = onRemoveCustomAlarmTone,
                        onOpenTimelineForCamera = onOpenTimelineForCamera,
                        modifier = Modifier.weight(1f)
                    )
                }

                1 -> {
                    CameraDetectTabContent(
                        camera = camera,
                        allCameras = allCameras,
                        bothCamerasScope = bothCamerasScope,
                        onSetScopeBoth = { bothCamerasScope = it },
                        showBoxes = prefs.survShowBoxes,
                        onToggleShowBoxes = onToggleShowBoxes,
                        verboseEnabled = verboseEnabled,
                        onToggleVerbose = { verboseEnabled = it },
                        onOpenNightDim = { showNightDim = true },
                        modelStatus = modelStatus,
                        onSelectModel = onSelectModel,
                        onDownloadModel = onDownloadModel,
                        liveOverlaysFlow = liveOverlaysFlow,
                        verboseLogsFlow = verboseLogsFlow,
                        onClearVerboseLogs = onClearVerboseLogs,
                        events = surveillanceEvents,
                        isGeminiBusy = isGeminiBusy,
                        feedbackMessage = surveillanceFeedback,
                        onDismissFeedback = onDismissFeedback,
                        onAskAiVideo = onAskAiVideo,
                        onOpenInTimeline = onOpenTimelineForCamera,
                        onDeleteEvent = onDeleteEvent,
                        modifier = Modifier.weight(1f)
                    )
                }

                else -> {
                    CameraAskAiTabContent(
                        camera = camera,
                        bothCamerasScope = bothCamerasScope,
                        onSetScopeBoth = { bothCamerasScope = it },
                        quotaSnapshot = quotaSnapshot,
                        summaries = surveillanceSummaries,
                        messages = qaMessages,
                        redFlags = redFlags,
                        isBusy = isGeminiBusy,
                        hasApiKey = prefs.geminiApiKey.isNotBlank(),
                        onGenerateCustomSummary = onGenerateCustomSummary,
                        onAskQuestion = onAskQuestion,
                        onOpenSettings = { showSettingsSheet = true },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        NightWatchDimOverlay(
            visible = showNightDim,
            isRunning = watchIsRunning || liveAiEnabled,
            activeCameraCount = if (watchIsRunning) 2 else 1,
            eventCount = surveillanceEvents.size,
            onDismiss = { showNightDim = false }
        )

        SurveillanceSettingsSheet(
            visible = showSettingsSheet,
            prefs = prefs,
            isGeminiBusy = isGeminiBusy,
            onDismiss = { showSettingsSheet = false },
            onTestAndSaveKey = onTestAndSaveKey,
            onRemoveKey = onRemoveKey,
            onUpdatePrefs = onUpdateSurvPrefs
        )
    }
}

@Composable
private fun ControlTabContent(
    camera: CameraDeviceState,
    titleName: String,
    ptzFeedback: String,
    onUpdatePtzFeedback: (String) -> Unit,
    miioProperties: List<MiioSpecProperty>,
    miotExpanded: Boolean,
    onToggleMiotExpanded: () -> Unit,
    mediaStatus: MediaPipelineStatus,
    alarmState: BurglarAlarmState,
    alarmPreset: AlarmPreset,
    customAlarmFileName: String,
    customAlarmDurationSec: Float,
    pttTapToTalk: Boolean,
    showAlarmPicker: Boolean,
    onToggleAlarmPicker: () -> Unit,
    onDismissAlarmPicker: () -> Unit,
    pttPermMessage: String?,
    customToneFeedback: String?,
    customToneIsError: Boolean,
    isImportingTone: Boolean,
    onClearCustomFeedback: () -> Unit,
    onCustomFeedback: (String, Boolean) -> Unit,
    onPickCustomAudio: () -> Unit,
    onRequestMicAndStart: () -> Unit,
    onHasMicPermission: () -> Boolean,
    onRequestMicOnly: () -> Unit,
    onSendPtz: (String, Int, Int) -> Unit,
    onSendPtzHoldStep: suspend (String, Int, Int) -> Triple<Int?, Int?, Int?>?,
    onTogglePtt: (Boolean, String) -> Unit,
    onTriggerAlarm: (String, Int) -> Unit,
    onStopAlarm: (String) -> Unit,
    onSetAlarmPreset: (AlarmPreset) -> Unit,
    onPreviewAlarm: (AlarmPreset) -> Unit,
    onStopAlarmPreview: () -> Unit,
    onRemoveCustomAlarmTone: () -> Unit,
    onOpenTimelineForCamera: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MiCamThemeTokens.colors
    val haptic = LocalHapticFeedback.current
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var toneMenuExpanded by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 28.dp + navBarBottom),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Two-Way Talk & Alarm + Compact Motor PTZ Control Card
        item(key = "control_ptz_ptt_card") {
            HairlineCard(shapeRadiusDp = 20, modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    val pttActive = mediaStatus.pttActive
                    val isCameraLive = camera.connectionState == ConnectionState.LIVE
                    val isAlarmThisCam = alarmState.active && alarmState.cameraId == camera.id
                    val pttColor = when {
                        !isCameraLive -> colors.surfaceSubtle
                        pttActive -> colors.crimson
                        mediaStatus.pttState == PttPipelineState.STARTING -> colors.amber
                        else -> WarmBlueAccent
                    }
                    val pttContentColor = if (isCameraLive) Color.White else colors.textTertiary
                    val pttTelemetry = when {
                        alarmState.active && alarmState.cameraId == camera.id ->
                            "Siren active • ${alarmState.remainingSec}s left"
                        alarmState.cooldownSec > 0 ->
                            "Cooldown (${alarmState.cooldownSec}s)"
                        alarmState.error != null -> alarmState.error
                        pttPermMessage != null -> pttPermMessage
                        mediaStatus.pttError != null -> mediaStatus.pttError
                        mediaStatus.pttActive || mediaStatus.pttPacketsSent > 0L ->
                            "${mediaStatus.pttPacketsSent} pkts • ${"%.1f".format(Locale.US, mediaStatus.pttPacketRatePps)} pkt/s"
                        else -> "8 kHz G.711 A-law"
                    }

                    // Side-by-side layout: Talk + Alarm on LEFT, Motor PTZ D-pad on RIGHT
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "Talk & Alarm",
                                    color = colors.textPrimary,
                                    fontFamily = SansFontFamily,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = pttTelemetry,
                                    color = if (mediaStatus.pttError != null || pttPermMessage != null || alarmState.active) colors.crimson else colors.textTertiary,
                                    style = TextStyle(fontFamily = MonoFontFamily, fontSize = 10.sp, fontFeatureSettings = "tnum"),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            if (pttTapToTalk) {
                                Button(
                                    onClick = onRequestMicAndStart,
                                    enabled = isCameraLive && !isAlarmThisCam,
                                    shape = RoundedCornerShape(14.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = pttColor,
                                        contentColor = pttContentColor,
                                        disabledContainerColor = colors.surfaceSubtle,
                                        disabledContentColor = colors.textTertiary
                                    ),
                                    contentPadding = PaddingValues(horizontal = 12.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("control_ptt_button")
                                ) {
                                    Icon(Icons.Rounded.Mic, null, modifier = Modifier.size(17.dp))
                                    Spacer(Modifier.size(6.dp))
                                    Text(
                                        text = when {
                                            !isCameraLive -> "Reconnecting…"
                                            pttActive -> "Stop"
                                            else -> "Tap to Talk"
                                        },
                                        fontFamily = SansFontFamily,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        fontSize = 12.sp
                                    )
                                }
                            } else {
                                val pttEnabled = isCameraLive && !isAlarmThisCam
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(if (pttEnabled) pttColor else pttColor.copy(alpha = 0.65f))
                                        .pointerInput(camera.id, pttEnabled) {
                                            if (!pttEnabled) return@pointerInput
                                            awaitEachGesture {
                                                val down = awaitFirstDown(requireUnconsumed = false)
                                                down.consume()
                                                if (!onHasMicPermission()) {
                                                    onRequestMicOnly()
                                                    waitForUpOrCancellation()
                                                    return@awaitEachGesture
                                                }
                                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                onTogglePtt(true, camera.id)
                                                waitForUpOrCancellation()
                                                onTogglePtt(false, camera.id)
                                            }
                                        }
                                        .semantics {
                                            role = Role.Button
                                            contentDescription = if (isCameraLive) "Hold to talk" else "Camera reconnecting"
                                        }
                                        .testTag("control_ptt_button"),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        modifier = Modifier.padding(horizontal = 10.dp)
                                    ) {
                                        Icon(Icons.Rounded.Mic, null, tint = pttContentColor, modifier = Modifier.size(17.dp))
                                        Text(
                                            text = when {
                                                !isCameraLive -> "Reconnecting…"
                                                pttActive -> "Release • ${mediaStatus.pttPacketsSent}"
                                                mediaStatus.pttState == PttPipelineState.STARTING -> "0x107 ACK…"
                                                else -> "Hold to Talk"
                                            },
                                            color = pttContentColor,
                                            fontFamily = SansFontFamily,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            fontSize = 12.sp
                                        )
                                    }
                                }
                            }

                            if (isAlarmThisCam) {
                                Button(
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onStopAlarm(camera.id)
                                        onDismissAlarmPicker()
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = colors.crimson, contentColor = Color.White),
                                    contentPadding = PaddingValues(horizontal = 12.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("control_alarm_stop_button")
                                ) {
                                    Icon(Icons.Rounded.Stop, null, modifier = Modifier.size(17.dp))
                                    Spacer(Modifier.size(4.dp))
                                    Text("STOP (${alarmState.remainingSec}s)", fontFamily = MonoFontFamily, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            } else {
                                val onCooldown = alarmState.cooldownSec > 0
                                Button(
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onToggleAlarmPicker()
                                    },
                                    enabled = isCameraLive && !onCooldown && !pttActive,
                                    shape = RoundedCornerShape(14.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = colors.crimsonContainer,
                                        contentColor = colors.crimson,
                                        disabledContainerColor = colors.surfaceSubtle,
                                        disabledContentColor = colors.textTertiary
                                    ),
                                    contentPadding = PaddingValues(horizontal = 12.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("control_alarm_button")
                                ) {
                                    Icon(Icons.Rounded.Campaign, null, modifier = Modifier.size(17.dp))
                                    Spacer(Modifier.size(5.dp))
                                    Text(
                                        text = if (onCooldown) "Wait ${alarmState.cooldownSec}s" else if (showAlarmPicker) "Hide Fire" else "Alarm",
                                        fontFamily = SansFontFamily,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                        }

                        // Compact Motor PTZ D-pad on RIGHT (stale pan/tilt degree pill removed)
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            CircularPtzDPad(
                                outerSize = 148.dp,
                                onDirectionTap = { pan, tilt, label ->
                                    onSendPtz(camera.id, pan, tilt)
                                    onUpdatePtzFeedback("MISS 0x112 → $label")
                                },
                                onDirectionHoldStep = { pan, tilt, label ->
                                    onUpdatePtzFeedback("Holding → $label")
                                    onSendPtzHoldStep(camera.id, pan, tilt)
                                }
                            )
                            Text(
                                text = ptzFeedback,
                                color = colors.textTertiary,
                                fontFamily = MonoFontFamily,
                                fontSize = 9.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = 148.dp)
                            )
                        }
                    }

                    HorizontalDivider(color = colors.hairline)

                    // Alarm / Test Tone Dropdown + Preview + Custom Audio Loader (always handy for tone testing)
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(modifier = Modifier.weight(1f)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(colors.surfaceSubtle)
                                        .border(1.dp, colors.hairlineStrong, RoundedCornerShape(12.dp))
                                        .clickable { toneMenuExpanded = true }
                                        .padding(horizontal = 10.dp)
                                        .testTag("alarm_preset_dropdown"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.GraphicEq,
                                        contentDescription = null,
                                        tint = if (alarmPreset.isPureSine) colors.emerald else colors.crimson,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = alarmPreset.label,
                                            color = colors.textPrimary,
                                            fontFamily = SansFontFamily,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = alarmPreset.subtitle,
                                            color = colors.textTertiary,
                                            fontFamily = MonoFontFamily,
                                            fontSize = 9.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Icon(
                                        imageVector = Icons.Rounded.ArrowDropDown,
                                        contentDescription = "Choose alarm tone",
                                        tint = colors.textSecondary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }

                                DropdownMenu(
                                    expanded = toneMenuExpanded,
                                    onDismissRequest = { toneMenuExpanded = false }
                                ) {
                                    AlarmPreset.entries.forEach { preset ->
                                        val selected = alarmPreset == preset
                                        DropdownMenuItem(
                                            text = {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                ) {
                                                    Column(modifier = Modifier.weight(1f)) {
                                                        Row(
                                                            verticalAlignment = Alignment.CenterVertically,
                                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                        ) {
                                                            Text(
                                                                text = preset.label,
                                                                fontFamily = SansFontFamily,
                                                                fontSize = 12.sp,
                                                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                                                color = colors.textPrimary
                                                            )
                                                            if (preset.isPureSine) {
                                                                Text(
                                                                    text = "PURE",
                                                                    fontFamily = MonoFontFamily,
                                                                    fontSize = 8.sp,
                                                                    fontWeight = FontWeight.Bold,
                                                                    color = colors.emerald,
                                                                    modifier = Modifier
                                                                        .clip(RoundedCornerShape(4.dp))
                                                                        .background(colors.emeraldContainer)
                                                                        .padding(horizontal = 4.dp, vertical = 1.dp)
                                                                )
                                                            }
                                                        }
                                                        Text(
                                                            text = preset.subtitle,
                                                            fontFamily = MonoFontFamily,
                                                            fontSize = 9.sp,
                                                            color = colors.textSecondary
                                                        )
                                                    }
                                                    if (selected) {
                                                        Icon(
                                                            imageVector = Icons.Rounded.Check,
                                                            contentDescription = null,
                                                            tint = WarmBlueAccent,
                                                            modifier = Modifier.size(16.dp)
                                                        )
                                                    }
                                                }
                                            },
                                            onClick = {
                                                toneMenuExpanded = false
                                                onClearCustomFeedback()
                                                onSetAlarmPreset(preset)
                                            },
                                            modifier = Modifier.testTag("alarm_preset_${preset.id}")
                                        )
                                    }
                                }
                            }

                            IconButton(
                                onClick = { onPreviewAlarm(alarmPreset) },
                                enabled = !isImportingTone && (alarmPreset != AlarmPreset.CUSTOM || customAlarmFileName.isNotBlank()),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(colors.surfaceSubtle)
                                    .border(1.dp, colors.hairline, RoundedCornerShape(12.dp))
                                    .testTag("alarm_preview_phone_button")
                            ) {
                                Icon(Icons.Rounded.PlayArrow, "Preview tone on phone", tint = colors.crimson, modifier = Modifier.size(20.dp))
                            }

                            IconButton(
                                onClick = onPickCustomAudio,
                                enabled = !isImportingTone,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(colors.surfaceSubtle)
                                    .border(1.dp, colors.hairline, RoundedCornerShape(12.dp))
                                    .testTag("alarm_load_custom_button")
                            ) {
                                if (isImportingTone) {
                                    CircularProgressIndicator(strokeWidth = 2.dp, color = colors.crimson, modifier = Modifier.size(18.dp))
                                } else {
                                    Icon(Icons.Rounded.AudioFile, "Load custom audio file", tint = colors.crimson, modifier = Modifier.size(19.dp))
                                }
                            }

                            if (customAlarmFileName.isNotBlank()) {
                                IconButton(
                                    onClick = {
                                        onRemoveCustomAlarmTone()
                                        onCustomFeedback("Custom tone removed", false)
                                    }
                                ) {
                                    Icon(Icons.Rounded.DeleteOutline, "Remove custom tone", tint = colors.crimson, modifier = Modifier.size(19.dp))
                                }
                            }
                        }

                        if (customAlarmFileName.isNotBlank()) {
                            Text(
                                text = "Custom: $customAlarmFileName (${"%.1f".format(Locale.US, customAlarmDurationSec)}s · 8 kHz PCMA8)",
                                color = colors.textSecondary,
                                fontFamily = MonoFontFamily,
                                fontSize = 10.sp
                            )
                        }
                        if (customToneFeedback != null) {
                            Text(
                                text = customToneFeedback,
                                color = if (customToneIsError) colors.crimson else colors.emerald,
                                fontFamily = MonoFontFamily,
                                fontSize = 10.sp
                            )
                        }
                    }

                    // Expandable Fire Duration Confirmation (3s | 5s | 10s)
                    AnimatedVisibility(
                        visible = showAlarmPicker && !isAlarmThisCam && alarmState.cooldownSec == 0,
                        enter = fadeIn(),
                        exit = fadeOut()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(colors.crimsonContainer)
                                .border(1.dp, colors.crimson.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Fire ${alarmPreset.label}:",
                                color = colors.crimson,
                                fontFamily = MonoFontFamily,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(3, 5, 10).forEach { sec ->
                                    val canFire = isCameraLive && (alarmPreset != AlarmPreset.CUSTOM || customAlarmFileName.isNotBlank())
                                    Box(
                                        modifier = Modifier
                                            .height(48.dp)
                                            .clickable(enabled = canFire) {
                                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                onStopAlarmPreview()
                                                onDismissAlarmPicker()
                                                onTriggerAlarm(camera.id, sec)
                                            }
                                            .testTag("alarm_duration_${sec}s"),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "${sec}s",
                                            color = if (canFire) Color.White else colors.textTertiary,
                                            fontFamily = MonoFontFamily,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(if (canFire) colors.crimson else colors.surfaceSubtle)
                                                .padding(horizontal = 14.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Timeline / Playback link card
        item(key = "control_timeline_card") {
            HairlineCard(
                shapeRadiusDp = 16,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onOpenTimelineForCamera(camera.did.ifBlank { camera.id }) }
                    .testTag("control_open_timeline_button")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(WarmBlueAccent.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.History, null, tint = WarmBlueAccent, modifier = Modifier.size(18.dp))
                        }
                        Column {
                            Text("Timeline / Playback", color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text("View $titleName microSD recordings", color = colors.textSecondary, fontFamily = MonoFontFamily, fontSize = 10.sp)
                        }
                    }
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "Open Timeline", tint = colors.textTertiary)
                }
            }
        }

        // Collapsible MIoT Properties (SIID 2/3/4/6/8) — collapsed by default
        item(key = "control_miot_accordion") {
            HairlineCard(shapeRadiusDp = 16, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onToggleMiotExpanded)
                            .padding(vertical = 2.dp)
                            .testTag("control_miot_accordion_toggle"),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Device Info & Safety (SIID 1/4)",
                            color = colors.textPrimary,
                            fontFamily = SansFontFamily,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Icon(
                            imageVector = if (miotExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = if (miotExpanded) "Collapse MIoT properties" else "Expand MIoT properties",
                            tint = colors.textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    AnimatedVisibility(visible = miotExpanded) {
                        Column(modifier = Modifier.padding(top = 8.dp)) {
                            miioProperties.forEachIndexed { idx, prop ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 7.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(
                                            text = "SIID ${prop.siid}",
                                            color = if (prop.readOnly) colors.amber else colors.textTertiary,
                                            fontFamily = MonoFontFamily,
                                            fontSize = 10.sp,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(if (prop.readOnly) colors.amberContainer else colors.surfaceSubtle)
                                                .padding(horizontal = 6.dp, vertical = 3.dp)
                                        )
                                        Text(prop.name, color = colors.textPrimary, fontFamily = SansFontFamily, fontSize = 12.sp)
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        if (prop.readOnly) {
                                            Icon(Icons.Rounded.Lock, "Read only", tint = colors.amber, modifier = Modifier.size(13.dp))
                                        }
                                        Text(prop.value, color = colors.textSecondary, fontFamily = MonoFontFamily, fontSize = 10.sp)
                                    }
                                }
                                if (idx < miioProperties.lastIndex) HorizontalDivider(color = colors.hairline)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Compact 176 dp circular segmented PTZ D-pad with crisp directional chevrons & Smart Hold-to-Move.
 */
@Composable
private fun CircularPtzDPad(
    onDirectionTap: (pan: Int, tilt: Int, label: String) -> Unit,
    onDirectionHoldStep: suspend (pan: Int, tilt: Int, label: String) -> Triple<Int?, Int?, Int?>?,
    outerSize: androidx.compose.ui.unit.Dp = 152.dp,
    modifier: Modifier = Modifier
) {
    val colors = MiCamThemeTokens.colors
    var activeDir by remember { mutableStateOf<String?>(null) }

    Box(
        modifier = modifier
            .size(outerSize)
            .clip(CircleShape)
            .background(colors.surface)
            .border(1.5.dp, colors.hairlineStrong, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val radius = size.minDimension / 2f
            val center = Offset(size.width / 2f, size.height / 2f)
            val innerRadius = radius * 0.36f
            drawCircle(color = colors.hairline.copy(alpha = 0.7f), radius = innerRadius, center = center, style = Stroke(width = 1.dp.toPx()))
            for (deg in listOf(45.0, 135.0, 225.0, 315.0)) {
                val rad = Math.toRadians(deg)
                drawLine(
                    color = colors.hairline.copy(alpha = 0.55f),
                    start = Offset(center.x + (innerRadius * cos(rad)).toFloat(), center.y + (innerRadius * sin(rad)).toFloat()),
                    end = Offset(center.x + (radius * cos(rad)).toFloat(), center.y + (radius * sin(rad)).toFloat()),
                    strokeWidth = 1.dp.toPx()
                )
            }
        }

        PtzHoldZone(
            dirKey = "UP", pan = 0, tilt = 1, label = "Tilt Up (op=3)",
            contentDescription = "Tilt up", testTag = "ptz_up_btn",
            icon = Icons.Rounded.KeyboardArrowUp, isActive = activeDir == "UP",
            onActiveChange = { activeDir = if (it) "UP" else null },
            onTap = onDirectionTap, onHoldStep = onDirectionHoldStep,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 2.dp).size(width = 64.dp, height = 48.dp)
        )
        PtzHoldZone(
            dirKey = "DOWN", pan = 0, tilt = -1, label = "Tilt Down (op=4)",
            contentDescription = "Tilt down", testTag = "ptz_down_btn",
            icon = Icons.Rounded.KeyboardArrowDown, isActive = activeDir == "DOWN",
            onActiveChange = { activeDir = if (it) "DOWN" else null },
            onTap = onDirectionTap, onHoldStep = onDirectionHoldStep,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 2.dp).size(width = 64.dp, height = 48.dp)
        )
        PtzHoldZone(
            dirKey = "LEFT", pan = -1, tilt = 0, label = "Pan Left (op=1)",
            contentDescription = "Pan left", testTag = "ptz_left_btn",
            icon = Icons.AutoMirrored.Rounded.KeyboardArrowLeft, isActive = activeDir == "LEFT",
            onActiveChange = { activeDir = if (it) "LEFT" else null },
            onTap = onDirectionTap, onHoldStep = onDirectionHoldStep,
            modifier = Modifier.align(Alignment.CenterStart).padding(start = 2.dp).size(width = 48.dp, height = 64.dp)
        )
        PtzHoldZone(
            dirKey = "RIGHT", pan = 1, tilt = 0, label = "Pan Right (op=2)",
            contentDescription = "Pan right", testTag = "ptz_right_btn",
            icon = Icons.AutoMirrored.Rounded.KeyboardArrowRight, isActive = activeDir == "RIGHT",
            onActiveChange = { activeDir = if (it) "RIGHT" else null },
            onTap = onDirectionTap, onHoldStep = onDirectionHoldStep,
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 2.dp).size(width = 48.dp, height = 64.dp)
        )

        Text(
            text = activeDir ?: "PTZ",
            color = if (activeDir != null) WarmBlueAccent else colors.textTertiary,
            fontFamily = MonoFontFamily,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun PtzHoldZone(
    dirKey: String,
    pan: Int,
    tilt: Int,
    label: String,
    contentDescription: String,
    testTag: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    isActive: Boolean,
    onActiveChange: (Boolean) -> Unit,
    onTap: (Int, Int, String) -> Unit,
    onHoldStep: suspend (Int, Int, String) -> Triple<Int?, Int?, Int?>?,
    modifier: Modifier = Modifier
) {
    val colors = MiCamThemeTokens.colors
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(RoundedCornerShape(26.dp))
            .pointerInput(dirKey) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    onActiveChange(true)
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)

                    var holdActive = true
                    val holdJob = scope.launch {
                        onTap(pan, tilt, label)
                        delay(260L)
                        while (holdActive) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            val res = onHoldStep(pan, tilt, label)
                            if (res == null) delay(180L)
                        }
                    }

                    waitForUpOrCancellation()
                    holdActive = false
                    holdJob.cancel()
                    onActiveChange(false)
                }
            }
            .semantics {
                role = Role.Button
                this.contentDescription = contentDescription
            }
            .testTag(testTag)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (isActive) WarmBlueAccent else colors.textPrimary,
            modifier = Modifier.size(if (isActive) 28.dp else 24.dp)
        )
    }
}
