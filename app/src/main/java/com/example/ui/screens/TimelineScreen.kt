package com.example.ui.screens

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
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
import com.example.core.data.ClipDownloadState
import com.example.core.data.db.ClipLedgerEntity
import com.example.core.data.db.MissingGapEntity
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.formatTitleCaseCameraName
import com.example.feature.timeline.GalleryClipTile
import com.example.feature.timeline.GalleryHourlyBucketTile
import com.example.feature.timeline.GalleryLevel2Item
import com.example.feature.timeline.GalleryMissingGapTile
import com.example.feature.timeline.NvrTimelineScrubber
import com.example.feature.timeline.TimelineEventFilter
import com.example.feature.timeline.TimelineExoPlayerCard
import com.example.feature.timeline.TimelineFormatters
import com.example.feature.timeline.TimelineGalleryHeader
import com.example.feature.timeline.TimelineMonthlyCalendarSheet
import com.example.feature.timeline.TimelineSourceTab
import com.example.feature.timeline.TimelineWeeklyDateStrip
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import com.example.ui.components.HairlineCard
import com.example.ui.components.ProfileAvatarButton
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SansFontFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

@Composable
fun TimelineScreen(
    cameras: List<CameraDeviceState>,
    clips: List<ClipLedgerEntity>,
    missingGaps: List<MissingGapEntity>,
    downloadStates: Map<String, ClipDownloadState>,
    thumbnailPaths: Map<String, String>,
    stagingUsedMb: Float,
    stagingCapMb: Int,
    isSyncing: Boolean,
    feedbackMessage: String?,
    surveillanceEvents: List<com.example.core.data.db.SurveillanceEventEntity> = emptyList(),
    initialCameraDid: String? = null,
    onConsumedInitialCamera: () -> Unit = {},
    onCancelActiveSync: () -> Unit = {},
    onSyncCameraTimeline: (String) -> Unit,
    onRequestThumbnail: (ClipLedgerEntity) -> Unit,
    onDownloadClip: (ClipLedgerEntity) -> Unit,
    onSaveClipsToPhone: (List<ClipLedgerEntity>) -> Unit,
    onClearLocalCacheForClips: (List<ClipLedgerEntity>) -> Unit,
    onClearAllLocalCache: () -> Unit,
    onSaveSnapshot: (ClipLedgerEntity, Long) -> Unit,
    onRequestPip: (String) -> Unit,
    onDismissFeedback: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    fun cameraKey(cam: CameraDeviceState): String = cam.did.ifBlank { cam.id }

    var selectedCameraDid by remember {
        mutableStateOf(initialCameraDid?.takeIf { it.isNotBlank() } ?: cameras.firstOrNull()?.let(::cameraKey) ?: "")
    }
    LaunchedEffect(initialCameraDid, cameras) {
        if (!initialCameraDid.isNullOrBlank()) {
            selectedCameraDid = initialCameraDid
            onConsumedInitialCamera()
        } else if (selectedCameraDid.isBlank() && cameras.isNotEmpty()) {
            selectedCameraDid = cameraKey(cameras.first())
        } else if (cameras.isNotEmpty() && cameras.none { cameraKey(it) == selectedCameraDid }) {
            selectedCameraDid = cameraKey(cameras.first())
        }
    }
    val selectedCamera = cameras.firstOrNull { cameraKey(it) == selectedCameraDid } ?: cameras.firstOrNull()
    val selectedCameraId = selectedCamera?.id ?: "groundfloor"

    var selectedDateKey by remember { mutableStateOf(TimelineFormatters.todayIstDateKey()) }
    var showMonthlySheet by remember { mutableStateOf(false) }
    var sourceTab by remember { mutableStateOf(TimelineSourceTab.MICRO_SD) }
    var eventFilter by remember { mutableStateOf(TimelineEventFilter.ALL) }
    var selectedHour by remember { mutableStateOf<Int?>(null) }
    var selectedClipIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var activeClipId by remember { mutableStateOf<String?>(null) }
    var playheadSecOfDay by remember { mutableIntStateOf(TimelineFormatters.nowSecondOfDayIst().coerceAtMost(43_200)) }
    var isFullscreen by remember { mutableStateOf(false) }

    BackHandler(enabled = isFullscreen || selectedClipIds.isNotEmpty() || selectedHour != null) {
        when {
            isFullscreen -> isFullscreen = false
            selectedClipIds.isNotEmpty() -> selectedClipIds = emptySet()
            selectedHour != null -> selectedHour = null
        }
    }

    val camClipsAllDates = remember(clips, selectedCameraId) {
        clips.filter { it.cameraId == selectedCameraId && it.rdtStartSec > 0L }
    }
    val camGapsAllDates = remember(missingGaps, selectedCameraId) {
        missingGaps.filter { it.cameraId == selectedCameraId }
    }
    val datesWithFootage = remember(camClipsAllDates) {
        camClipsAllDates.map { it.dateKey }.filter { it.isNotBlank() }.toSet()
    }
    val datesWithGaps = remember(camGapsAllDates) {
        camGapsAllDates.map { it.dateKey }.filter { it.isNotBlank() }.toSet()
    }

    var autoSyncedCameraIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    // Automatically trigger RDT 6 sync once per camera on first visit when LIVE and ledger is empty
    LaunchedEffect(selectedCameraId, cameras, isSyncing, camClipsAllDates.size) {
        val cam = cameras.firstOrNull { it.id == selectedCameraId } ?: return@LaunchedEffect
        val isLive = cam.connectionState == com.example.core.protocol.ConnectionState.LIVE
        if (isLive && !isSyncing && camClipsAllDates.isEmpty() && selectedCameraId !in autoSyncedCameraIds) {
            autoSyncedCameraIds = autoSyncedCameraIds + selectedCameraId
            onSyncCameraTimeline(selectedCameraId)
        }
    }

    // Jump to newest date that has RDT 6 footage if today is empty
    LaunchedEffect(datesWithFootage, selectedCameraId) {
        if (datesWithFootage.isNotEmpty() && selectedDateKey !in datesWithFootage) {
            selectedDateKey = datesWithFootage.maxOrNull() ?: selectedDateKey
        }
    }

    val dayClipsRaw by produceState(initialValue = emptyList(), camClipsAllDates, selectedDateKey) {
        value = withContext(Dispatchers.Default) {
            camClipsAllDates.filter { it.dateKey == selectedDateKey }.sortedBy { it.rdtStartSec }
        }
    }
    val dayGaps by produceState(initialValue = emptyList(), camGapsAllDates, selectedDateKey) {
        value = withContext(Dispatchers.Default) {
            camGapsAllDates.filter { it.dateKey == selectedDateKey }.sortedBy { it.gapStartMs }
        }
    }

    val filteredDayClips by produceState(initialValue = emptyList(), dayClipsRaw, sourceTab, eventFilter) {
        value = withContext(Dispatchers.IO) {
            dayClipsRaw.filter { clip ->
                val matchesSource = when (sourceTab) {
                    TimelineSourceTab.LOCAL -> !clip.localPath.isNullOrBlank() && File(clip.localPath).exists()
                    TimelineSourceTab.MICRO_SD -> true
                }
                val matchesEvent = when (eventFilter) {
                    TimelineEventFilter.ALL -> true
                    TimelineEventFilter.POWER_CUTS -> false
                    TimelineEventFilter.PERSON -> clip.eventType.contains("person", ignoreCase = true)
                    TimelineEventFilter.PETS -> clip.eventType.contains("pet", ignoreCase = true) || clip.eventType.contains("dog", ignoreCase = true) || clip.eventType.contains("cat", ignoreCase = true)
                    TimelineEventFilter.MOTION -> clip.eventType.contains("motion", ignoreCase = true)
                    TimelineEventFilter.SUSPICIOUS -> clip.eventType.contains("suspicious", ignoreCase = true) || clip.eventType.contains("alert", ignoreCase = true)
                }
                matchesSource && matchesEvent
            }
        }
    }

    val daySurvMarkers = remember(surveillanceEvents, selectedCameraId, selectedCameraDid, selectedDateKey, eventFilter) {
        val camTitle = formatTitleCaseCameraName(selectedCamera?.displayName ?: selectedCameraId)
        surveillanceEvents
            .filter { ev ->
                val matchCam = ev.cameraDid == selectedCameraDid || ev.cameraDid == selectedCameraId
                val matchDate = com.example.feature.surveillance.ZoneAndCoordMapper.formatDateKeyIst(ev.timestampMs) == selectedDateKey
                val matchFilter = when (eventFilter) {
                    TimelineEventFilter.ALL -> true
                    TimelineEventFilter.POWER_CUTS -> false
                    TimelineEventFilter.PERSON -> ev.label.equals("person", ignoreCase = true)
                    TimelineEventFilter.PETS -> com.example.feature.surveillance.CocoCategory.categoryForLabel(ev.label) == com.example.feature.surveillance.CocoCategory.PETS
                    TimelineEventFilter.MOTION -> ev.kind == "MOTION"
                    TimelineEventFilter.SUSPICIOUS -> ev.aiSuspicious || ev.kind == "CROSS_CAM"
                }
                matchCam && matchDate && matchFilter
            }
            .map { ev ->
                val box = com.example.feature.surveillance.ZoneAndCoordMapper.decodeBoxJson(ev.bboxNormJson)
                com.example.feature.surveillance.TimelineEventMarker(
                    eventId = ev.id,
                    timestampMs = ev.timestampMs,
                    secOfDay = TimelineFormatters.secondOfDayFromEpochSec(ev.timestampMs / 1000L),
                    kind = ev.kind,
                    label = ev.label,
                    confidence = ev.confidence,
                    zoneName = ev.zoneName,
                    snapshotPath = ev.snapshotPath,
                    bboxNormJson = ev.bboxNormJson,
                    aiSuspicious = ev.aiSuspicious,
                    caption = com.example.feature.surveillance.ZoneAndCoordMapper.formatPinpointCaption(
                        cameraName = camTitle,
                        label = ev.label,
                        confidence = ev.confidence,
                        zoneName = ev.zoneName,
                        box = box,
                        timestampMs = ev.timestampMs
                    )
                )
            }
            .sortedBy { it.secOfDay }
    }
    var selectedMarker by remember(selectedCameraId, selectedDateKey) {
        mutableStateOf<com.example.feature.surveillance.TimelineEventMarker?>(null)
    }

    val activeClip = remember(dayClipsRaw, activeClipId) {
        dayClipsRaw.firstOrNull { it.id == activeClipId }
            ?: dayClipsRaw.lastOrNull()
    }
    val activeThumbPath = activeClip?.let { thumbnailPaths["${it.cameraId}_${it.rdtStartSec}"] }

    val hourlyBuckets by produceState(initialValue = emptyList(), filteredDayClips, dayGaps, eventFilter) {
        value = withContext(Dispatchers.Default) {
            val gapsForBuckets = if (eventFilter == TimelineEventFilter.ALL || eventFilter == TimelineEventFilter.POWER_CUTS) dayGaps else emptyList()
            TimelineFormatters.buildHourlyBuckets(filteredDayClips, gapsForBuckets)
        }
    }

    val level2Items by produceState(initialValue = emptyList(), filteredDayClips, dayGaps, selectedHour, eventFilter) {
        val h = selectedHour
        value = if (h == null) {
            emptyList()
        } else {
            withContext(Dispatchers.Default) {
                val gapsForHour = if (eventFilter == TimelineEventFilter.ALL || eventFilter == TimelineEventFilter.POWER_CUTS) dayGaps else emptyList()
                TimelineFormatters.buildLevel2Items(filteredDayClips, gapsForHour, h)
            }
        }
    }

    if (isFullscreen) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            TimelineExoPlayerCard(
                activeClip = activeClip,
                thumbnailPath = activeThumbPath,
                downloadState = activeClip?.let { downloadStates[it.id] },
                isFullscreen = true,
                onToggleFullscreen = { isFullscreen = false },
                onDownloadClip = onDownloadClip,
                onSnapshot = onSaveSnapshot,
                onSaveClip = { onSaveClipsToPhone(listOf(it)) },
                onRequestPip = { onRequestPip(selectedCameraId) },
                onPlaybackPositionSecChanged = { playheadSecOfDay = it }
            )
        }
        return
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
            // Header: Camera switcher pill + Sync SD + Profile Avatar
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Timeline",
                            color = colors.textPrimary,
                            fontFamily = SansFontFamily,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "${camClipsAllDates.size} SD clips • ${"%.0f".format(Locale.US, stagingUsedMb)} / $stagingCapMb MB local",
                            color = colors.textSecondary,
                            fontFamily = MonoFontFamily,
                            fontSize = 10.sp
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        IconButton(
                            onClick = { onSyncCameraTimeline(selectedCameraId) },
                            enabled = !isSyncing,
                            modifier = Modifier.testTag("timeline_sync_sd_btn")
                        ) {
                            if (isSyncing) {
                                CircularProgressIndicator(color = colors.textPrimary, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                            } else {
                                Icon(Icons.Rounded.Refresh, contentDescription = "Sync RDT 6 microSD index", tint = colors.textPrimary)
                            }
                        }
                        ProfileAvatarButton(onClick = onOpenSettings)
                    }
                }
            }

            // Camera Switcher Pill keyed strictly by exact camera.did (fallback camera.id)
            item {
                data class SwitcherEntry(val key: String, val camId: String, val label: String, val isLive: Boolean)
                val switcherItems = cameras
                    .map { cam ->
                        SwitcherEntry(
                            key = cameraKey(cam),
                            camId = cam.id,
                            label = formatTitleCaseCameraName(cam.displayName),
                            isLive = cam.connectionState == com.example.core.protocol.ConnectionState.LIVE
                        )
                    }
                    .ifEmpty {
                        listOf(
                            SwitcherEntry("groundfloor", "groundfloor", "Ground Floor", false),
                            SwitcherEntry("mainfloor", "mainfloor", "Main Floor", false)
                        )
                    }
                val activeIndex = switcherItems.indexOfFirst { it.key == selectedCameraDid }.coerceAtLeast(0)
                val trackRadius = 12.dp
                val pillRadius = 9.dp
                val gap = 4.dp

                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(trackRadius))
                        .background(colors.surfaceSubtle)
                        .border(1.dp, colors.hairline, RoundedCornerShape(trackRadius))
                        .padding(4.dp)
                ) {
                    val count = switcherItems.size.coerceAtLeast(1)
                    val segmentWidth = (maxWidth - gap * (count - 1)) / count
                    val indicatorOffset by animateDpAsState(
                        targetValue = (segmentWidth + gap) * activeIndex,
                        animationSpec = spring(dampingRatio = 0.85f, stiffness = 520f),
                        label = "timeline_cam_pill_offset"
                    )

                    Box(
                        modifier = Modifier
                            .offset(x = indicatorOffset)
                            .width(segmentWidth)
                            .height(44.dp)
                            .clip(RoundedCornerShape(pillRadius))
                            .background(colors.accentPrimary)
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(gap)
                    ) {
                        switcherItems.forEach { entry ->
                            val active = entry.key == selectedCameraDid
                            val fgColor by animateColorAsState(
                                targetValue = if (active) colors.onAccentPrimary else colors.textSecondary,
                                animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing),
                                label = "timeline_cam_fg"
                            )
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp)
                                    .clip(RoundedCornerShape(pillRadius))
                                    .clickable {
                                        if (selectedCameraDid != entry.key) {
                                            onCancelActiveSync()
                                            selectedCameraDid = entry.key
                                            selectedHour = null
                                            selectedClipIds = emptySet()
                                            activeClipId = null
                                            ConnectionTraceLog.userAction("Timeline", "select camera -> ${entry.label}")
                                            val hasCached = clips.any { it.cameraId == entry.camId && it.rdtStartSec > 0L }
                                            if (entry.isLive && !hasCached) {
                                                autoSyncedCameraIds = autoSyncedCameraIds + entry.camId
                                                onSyncCameraTimeline(entry.camId)
                                            }
                                        }
                                    }
                                    .testTag("timeline_cam_${entry.camId}"),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Videocam,
                                    contentDescription = null,
                                    tint = fgColor,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = entry.label,
                                    color = fgColor,
                                    fontFamily = SansFontFamily,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            // Inline Feedback Banner
            if (feedbackMessage != null) {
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
                            Icon(Icons.Rounded.Close, contentDescription = "Dismiss message", tint = colors.textSecondary, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }

            // Weekly Strip + Monthly Sheet Trigger
            item {
                TimelineWeeklyDateStrip(
                    selectedDateKey = selectedDateKey,
                    datesWithFootage = datesWithFootage,
                    datesWithGaps = datesWithGaps,
                    onSelectDate = { date ->
                        selectedDateKey = date
                        selectedHour = null
                        selectedClipIds = emptySet()
                    },
                    onOpenMonthlyCalendar = { showMonthlySheet = true }
                )
            }

            // 16:9 Media3 ExoPlayer Viewport
            item {
                TimelineExoPlayerCard(
                    activeClip = activeClip,
                    thumbnailPath = activeThumbPath,
                    downloadState = activeClip?.let { downloadStates[it.id] },
                    isFullscreen = false,
                    onToggleFullscreen = { isFullscreen = true },
                    onDownloadClip = onDownloadClip,
                    onSnapshot = onSaveSnapshot,
                    onSaveClip = { onSaveClipsToPhone(listOf(it)) },
                    onRequestPip = { onRequestPip(selectedCameraId) },
                    onPlaybackPositionSecChanged = { playheadSecOfDay = it }
                )
            }

            // Custom Canvas NVR Timeline Scrubber
            item {
                NvrTimelineScrubber(
                    selectedDateKey = selectedDateKey,
                    playheadSecOfDay = playheadSecOfDay,
                    clips = dayClipsRaw,
                    gaps = dayGaps,
                    surveillanceMarkers = daySurvMarkers,
                    onPlayheadChanged = { sec ->
                        val maxSec = if (selectedDateKey == TimelineFormatters.todayIstDateKey()) {
                            TimelineFormatters.nowSecondOfDayIst()
                        } else {
                            86_399
                        }
                        val clampedSec = sec.coerceIn(0, maxSec)
                        playheadSecOfDay = clampedSec
                        val nearest = dayClipsRaw.firstOrNull { clip ->
                            val cs = TimelineFormatters.secondOfDayFromEpochSec(clip.rdtStartSec)
                            clampedSec in cs..(cs + clip.durationSec.coerceAtLeast(60))
                        }
                        if (nearest != null) activeClipId = nearest.id
                    },
                    onStepDate = { delta ->
                        val target = TimelineFormatters.shiftDateKey(selectedDateKey, delta)
                        if (!TimelineFormatters.isFutureDateKey(target)) {
                            selectedDateKey = target
                            selectedHour = null
                            if (target == TimelineFormatters.todayIstDateKey()) {
                                playheadSecOfDay = playheadSecOfDay.coerceAtMost(TimelineFormatters.nowSecondOfDayIst())
                            }
                        }
                    },
                    onJumpPrevious = {
                        val prev = dayClipsRaw.lastOrNull {
                            TimelineFormatters.secondOfDayFromEpochSec(it.rdtStartSec) < playheadSecOfDay - 30
                        } ?: dayClipsRaw.firstOrNull()
                        if (prev != null) {
                            activeClipId = prev.id
                            playheadSecOfDay = TimelineFormatters.secondOfDayFromEpochSec(prev.rdtStartSec)
                        }
                    },
                    onJumpNext = {
                        val next = dayClipsRaw.firstOrNull {
                            TimelineFormatters.secondOfDayFromEpochSec(it.rdtStartSec) > playheadSecOfDay + 30
                        } ?: dayClipsRaw.lastOrNull()
                        if (next != null) {
                            activeClipId = next.id
                            playheadSecOfDay = TimelineFormatters.secondOfDayFromEpochSec(next.rdtStartSec)
                        }
                    }
                )
            }

            // Compact Watch Marker Jump Chips + Selected Marker Mini-Preview
            if (daySurvMarkers.isNotEmpty()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            daySurvMarkers.take(12).forEach { marker ->
                                val dotColor = when {
                                    marker.aiSuspicious || marker.kind == "CROSS_CAM" -> Color(0xFFEF4444)
                                    marker.label.equals("person", ignoreCase = true) -> Color(0xFF3B82F6)
                                    com.example.feature.surveillance.CocoCategory.categoryForLabel(marker.label) ==
                                        com.example.feature.surveillance.CocoCategory.PETS -> Color(0xFF22C55E)
                                    com.example.feature.surveillance.CocoCategory.categoryForLabel(marker.label) ==
                                        com.example.feature.surveillance.CocoCategory.VEHICLES -> Color(0xFFF59E0B)
                                    else -> Color(0xFFF97316)
                                }
                                val active = selectedMarker?.eventId == marker.eventId
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (active) colors.surfaceSubtle else colors.surface)
                                        .border(1.dp, if (active) dotColor else colors.hairline, RoundedCornerShape(999.dp))
                                        .clickable {
                                            selectedMarker = marker
                                            playheadSecOfDay = marker.secOfDay
                                            val nearest = dayClipsRaw.firstOrNull { clip ->
                                                val cs = TimelineFormatters.secondOfDayFromEpochSec(clip.rdtStartSec)
                                                marker.secOfDay in cs..(cs + clip.durationSec.coerceAtLeast(60))
                                            }
                                            if (nearest != null) activeClipId = nearest.id
                                        }
                                        .padding(horizontal = 10.dp, vertical = 10.dp)
                                        .testTag("timeline_marker_chip_${marker.eventId}"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .clip(androidx.compose.foundation.shape.CircleShape)
                                            .background(dotColor)
                                    )
                                    Text(
                                        text = "${marker.label.replaceFirstChar { it.uppercase() }} ${TimelineFormatters.formatSecondsOfDay(marker.secOfDay).take(5)}",
                                        color = colors.textPrimary,
                                        fontFamily = MonoFontFamily,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }

                        selectedMarker?.let { mk ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(colors.surface)
                                    .border(1.dp, colors.hairlineStrong, RoundedCornerShape(14.dp))
                                    .padding(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                if (mk.snapshotPath.isNotBlank()) {
                                    coil.compose.AsyncImage(
                                        model = File(mk.snapshotPath),
                                        contentDescription = mk.caption,
                                        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                                        modifier = Modifier
                                            .size(width = 76.dp, height = 44.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                    )
                                }
                                Text(
                                    text = mk.caption,
                                    color = colors.textPrimary,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 10.sp,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = { selectedMarker = null }) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Close preview", tint = colors.textSecondary, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }

            // Extensible Event Filter Chips
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TimelineEventFilter.entries.forEach { filter ->
                        val active = filter == eventFilter
                        val isGapChip = filter == TimelineEventFilter.POWER_CUTS
                        val chipBg by animateColorAsState(
                            targetValue = when {
                                active && isGapChip -> colors.amber
                                active -> colors.accentPrimary
                                else -> colors.surface
                            },
                            animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing),
                            label = "timeline_filter_bg"
                        )
                        val chipBorder by animateColorAsState(
                            targetValue = if (active) Color.Transparent else colors.hairline,
                            animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing),
                            label = "timeline_filter_border"
                        )
                        val chipFg by animateColorAsState(
                            targetValue = when {
                                active && isGapChip -> Color.Black
                                active -> colors.onAccentPrimary
                                else -> colors.textSecondary
                            },
                            animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing),
                            label = "timeline_filter_fg"
                        )
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(chipBg)
                                .border(1.dp, chipBorder, RoundedCornerShape(999.dp))
                                .clickable { eventFilter = filter }
                                .padding(horizontal = 14.dp, vertical = 12.dp)
                                .testTag("timeline_filter_${filter.name.lowercase()}"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            if (isGapChip) {
                                Icon(
                                    imageVector = Icons.Rounded.FlashOff,
                                    contentDescription = null,
                                    tint = if (active) Color.Black else colors.amber,
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                            Text(
                                text = filter.label,
                                color = chipFg,
                                fontFamily = SansFontFamily,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    if (stagingUsedMb > 0.1f) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(colors.surface)
                                .border(1.dp, colors.hairline, RoundedCornerShape(999.dp))
                                .clickable(onClick = onClearAllLocalCache)
                                .padding(horizontal = 14.dp, vertical = 12.dp)
                                .testTag("timeline_clear_all_cache_btn"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = colors.crimson, modifier = Modifier.size(14.dp))
                            Text(
                                "Clear Cache",
                                color = colors.crimson,
                                fontFamily = SansFontFamily,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }

            // All playback videos 2-level Gallery Header
            item {
                TimelineGalleryHeader(
                    sourceTab = sourceTab,
                    selectedHour = selectedHour,
                    selectedClipIds = selectedClipIds,
                    onSelectSourceTab = {
                        sourceTab = it
                        selectedHour = null
                        selectedClipIds = emptySet()
                    },
                    onBackToHours = { selectedHour = null },
                    onClearSelection = { selectedClipIds = emptySet() },
                    onSaveSelectedToPhone = {
                        val sel = dayClipsRaw.filter { it.id in selectedClipIds }
                        onSaveClipsToPhone(sel)
                        selectedClipIds = emptySet()
                    },
                    onClearSelectedCache = {
                        val sel = dayClipsRaw.filter { it.id in selectedClipIds }
                        onClearLocalCacheForClips(sel)
                        selectedClipIds = emptySet()
                    }
                )
            }

            // Level 1: 3-column Hourly Grid (00:00–23:00) OR Level 2: 3-column 60-minute Clip Grid
            if (selectedHour == null) {
                if (hourlyBuckets.isEmpty()) {
                    item {
                        HairlineCard(
                            shapeRadiusDp = 20,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = if (dayClipsRaw.isEmpty()) "No RDT 6 index for this date yet" else "No matching clips for this filter",
                                    color = colors.textPrimary,
                                    fontFamily = SansFontFamily,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Tap the refresh icon above to sync the camera's microSD timeline.",
                                    color = colors.textSecondary,
                                    fontFamily = SansFontFamily,
                                    fontSize = 12.sp,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                } else {
                    items(
                        items = hourlyBuckets.chunked(3),
                        key = { row -> "hr_${row.first().hour}" },
                        contentType = { "hourly_row" }
                    ) { row ->
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { bucket ->
                                val rep = bucket.representativeClip
                                val thumbPath = rep?.let { thumbnailPaths["${it.cameraId}_${it.rdtStartSec}"] }
                                val onBucketClick = remember(bucket.hour) { { selectedHour = bucket.hour } }
                                GalleryHourlyBucketTile(
                                    bucket = bucket,
                                    thumbnailPath = thumbPath,
                                    onRequestThumb = onRequestThumbnail,
                                    onClick = onBucketClick,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            } else {
                items(
                    items = level2Items.chunked(3),
                    key = { row -> "l2_${row.first().key}" },
                    contentType = { "l2_row" }
                ) { row ->
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { item ->
                            when (item) {
                                is GalleryLevel2Item.ClipItem -> {
                                    val clip = item.clip
                                    val thumbPath = thumbnailPaths["${clip.cameraId}_${clip.rdtStartSec}"]
                                    val isSel = clip.id in selectedClipIds
                                    val onClipClick = remember(clip.id, selectedClipIds, isSel) {
                                        {
                                            if (selectedClipIds.isNotEmpty()) {
                                                selectedClipIds = if (isSel) selectedClipIds - clip.id else selectedClipIds + clip.id
                                            } else {
                                                activeClipId = clip.id
                                                playheadSecOfDay = TimelineFormatters.secondOfDayFromEpochSec(clip.rdtStartSec)
                                                if (clip.localPath.isNullOrBlank()) {
                                                    onDownloadClip(clip)
                                                }
                                            }
                                        }
                                    }
                                    val onClipLongPress = remember(clip.id, isSel) {
                                        { selectedClipIds = if (isSel) selectedClipIds - clip.id else selectedClipIds + clip.id }
                                    }
                                    GalleryClipTile(
                                        clip = clip,
                                        thumbnailPath = thumbPath,
                                        downloadState = downloadStates[clip.id],
                                        isSelected = isSel,
                                        inMultiSelect = selectedClipIds.isNotEmpty(),
                                        isActive = clip.id == activeClip?.id,
                                        onRequestThumb = onRequestThumbnail,
                                        onClick = onClipClick,
                                        onLongPress = onClipLongPress,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                is GalleryLevel2Item.GapItem -> {
                                    GalleryMissingGapTile(
                                        gap = item.gap,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }

    TimelineMonthlyCalendarSheet(
        visible = showMonthlySheet,
        selectedDateKey = selectedDateKey,
        datesWithFootage = datesWithFootage,
        datesWithGaps = datesWithGaps,
        onSelectDate = { date ->
            selectedDateKey = date
            selectedHour = null
            selectedClipIds = emptySet()
        },
        onDismiss = { showMonthlySheet = false }
    )
}
