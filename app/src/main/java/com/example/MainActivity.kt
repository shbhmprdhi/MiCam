package com.example

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.example.core.stream.AlarmPreset
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.example.core.data.StartupPerfTracker
import com.example.core.labs.JankStatsTracker
import com.example.core.labs.LabReportExporter
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.StreamQuality
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import com.example.ui.MiCamViewModel
import com.example.ui.components.ConnectionTraceSheet
import com.example.ui.components.FloatingPillNavBar
import com.example.ui.components.MiCamBottomTab
import com.example.ui.navigation.BackupRoute
import com.example.ui.navigation.CameraControlRoute
import com.example.ui.navigation.HomeRoute
import com.example.ui.navigation.LabsRoute
import com.example.ui.navigation.OnboardingRoute
import com.example.ui.navigation.QuickView2KRoute
import com.example.ui.navigation.TimelineRoute
import com.example.ui.screens.BackupScreen
import com.example.ui.screens.CameraControlScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.LabsScreen
import com.example.ui.screens.OnboardingScreen
import com.example.ui.screens.QuickView2KScreen
import com.example.ui.screens.SettingsOverlay
import com.example.ui.screens.TimelineScreen
import com.example.ui.theme.MiCamTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MiCamViewModel by viewModels {
        MiCamViewModel.factory((application as MiCamApp).repository)
    }

    private var pausedForBackground = false
    private var jankStatsTracker: JankStatsTracker? = null

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val activeId = viewModel.activePipCameraId.value
                ?: viewModel.uiState.value.cameras.firstOrNull()?.id
                ?: return
            val currentCam = viewModel.uiState.value.cameras.firstOrNull { it.id == activeId }
            val updatedCam = when (intent?.action) {
                ACTION_PIP_MUTE -> {
                    viewModel.toggleMute(activeId)
                    currentCam?.copy(isMuted = !currentCam.isMuted)
                }
                ACTION_PIP_SWITCH -> {
                    viewModel.switchActivePipCamera()
                    val nextId = viewModel.activePipCameraId.value
                    viewModel.uiState.value.cameras.firstOrNull { it.id == nextId }
                }
                ACTION_PIP_QUALITY -> {
                    viewModel.togglePipQuality(activeId)
                    currentCam?.copy(
                        activeQuality = if (currentCam.activeQuality == StreamQuality.UHD_2K) {
                            StreamQuality.SD_360P
                        } else {
                            StreamQuality.UHD_2K
                        }
                    )
                }
                else -> currentCam
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode && updatedCam != null) {
                setPictureInPictureParams(buildPipParams(updatedCam))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        StartupPerfTracker.markMainActivityOnCreate()
        StartupPerfTracker.onDualReadyCallback = {
            runOnUiThread { runCatching { reportFullyDrawn() } }
        }
        handleWidgetIntent(intent)

        val filter = IntentFilter().apply {
            addAction(ACTION_PIP_MUTE)
            addAction(ACTION_PIP_SWITCH)
            addAction(ACTION_PIP_QUALITY)
        }
        ContextCompat.registerReceiver(this, pipReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        setContent {
            // Narrow root state so camera telemetry ticks NEVER recompose MiCamTheme, NavHost, or FloatingPillNavBar
            val shellFlow = remember(viewModel) {
                viewModel.uiState
                    .map { RootShellState(it.prefs.darkTheme, it.prefs.onboardingCompleted, it.initialized) }
                    .distinctUntilChanged()
            }
            val shellState by shellFlow.collectAsStateWithLifecycle(
                initialValue = RootShellState(
                    darkTheme = viewModel.uiState.value.prefs.darkTheme,
                    onboardingCompleted = viewModel.initialFastBootHasSession,
                    initialized = false
                )
            )
            val settingsVisible by viewModel.settingsVisible.collectAsStateWithLifecycle()
            val traceVisible by viewModel.traceSheetVisible.collectAsStateWithLifecycle()
            val isInPipMode by viewModel.isInPipMode.collectAsStateWithLifecycle()

            val navController = rememberNavController()
            val backStackEntry by navController.currentBackStackEntryAsState()
            val currentDest = backStackEntry?.destination

            LaunchedEffect(Unit) {
                withFrameNanos { StartupPerfTracker.markFirstUiFrame() }
                if (jankStatsTracker == null) {
                    val tracker = JankStatsTracker(this@MainActivity)
                    jankStatsTracker = tracker
                    lifecycleScope.launch {
                        tracker.snapshot.collect { snap -> viewModel.updateJankSnapshot(snap) }
                    }
                }
            }

            // Tag active screen for Jetpack JankStats frame attribution
            val screenTag = when {
                currentDest?.hasRoute(HomeRoute::class) == true -> "Home"
                currentDest?.hasRoute(QuickView2KRoute::class) == true -> "QuickView2K"
                currentDest?.hasRoute(TimelineRoute::class) == true -> "Timeline"
                currentDest?.hasRoute(BackupRoute::class) == true -> "Backup"
                currentDest?.hasRoute(LabsRoute::class) == true -> "Labs"
                currentDest?.hasRoute(CameraControlRoute::class) == true -> "CameraControl"
                currentDest?.hasRoute(OnboardingRoute::class) == true -> "Onboarding"
                else -> "Home"
            }
            LaunchedEffect(screenTag) {
                jankStatsTracker?.setScreenTag(screenTag)
                jankStatsTracker?.setSuspectedState("TabSwitch->$screenTag")
                viewModel.onScreenEntered(screenTag)
                delay(400L)
                jankStatsTracker?.setSuspectedState("steady")
            }

            // Deep-link from home-screen widgets directly into CameraControl
            val pendingWidgetDid by widgetLaunchDid.collectAsStateWithLifecycle()
            LaunchedEffect(pendingWidgetDid, shellState.initialized, shellState.onboardingCompleted) {
                val did = pendingWidgetDid ?: return@LaunchedEffect
                if (!shellState.initialized) return@LaunchedEffect
                if (!shellState.onboardingCompleted) {
                    widgetLaunchDid.value = null
                    return@LaunchedEffect
                }
                val camId = viewModel.uiState.value.cameras.firstOrNull { it.did == did || it.id == did }?.id ?: did
                com.example.core.data.BootGate.open("user_tab_tap")
                navController.navigate(CameraControlRoute(camId, initialTab = 0)) {
                    launchSingleTop = true
                }
                widgetLaunchDid.value = null
            }

            // Deep-link from PiP expand / 2K action directly into QuickView2K of the current camera
            val pendingQuickViewDid by widgetQuickViewDid.collectAsStateWithLifecycle()
            LaunchedEffect(pendingQuickViewDid, shellState.initialized, shellState.onboardingCompleted) {
                val did = pendingQuickViewDid ?: return@LaunchedEffect
                if (!shellState.initialized) return@LaunchedEffect
                if (!shellState.onboardingCompleted) {
                    widgetQuickViewDid.value = null
                    return@LaunchedEffect
                }
                val camId = viewModel.uiState.value.cameras.firstOrNull { it.did == did || it.id == did }?.id ?: did
                com.example.core.data.BootGate.open("user_tab_tap")
                navController.navigate(QuickView2KRoute(camId, fromControl = false)) {
                    launchSingleTop = true
                }
                widgetQuickViewDid.value = null
            }

            // Route reactively when onboarding status changes after Tink finishes decrypting
            LaunchedEffect(shellState.onboardingCompleted, shellState.initialized) {
                if (!shellState.initialized) return@LaunchedEffect
                if (shellState.onboardingCompleted && currentDest?.hasRoute(OnboardingRoute::class) == true) {
                    navController.navigate(HomeRoute) {
                        popUpTo(OnboardingRoute) { inclusive = true }
                    }
                } else if (!shellState.onboardingCompleted && currentDest?.hasRoute(OnboardingRoute::class) != true) {
                    navController.navigate(OnboardingRoute) {
                        popUpTo(0) { inclusive = true }
                    }
                }
            }

            val selectedTab: MiCamBottomTab? = when {
                currentDest?.hasRoute(HomeRoute::class) == true -> MiCamBottomTab.HOME
                currentDest?.hasRoute(TimelineRoute::class) == true -> MiCamBottomTab.TIMELINE
                currentDest?.hasRoute(BackupRoute::class) == true -> MiCamBottomTab.BACKUP
                currentDest?.hasRoute(LabsRoute::class) == true -> MiCamBottomTab.LABS
                else -> null
            }

            MiCamTheme(darkTheme = shellState.darkTheme) {
                Box(modifier = Modifier.fillMaxSize()) {
                    NavHost(
                        navController = navController,
                        startDestination = if (viewModel.initialFastBootHasSession) HomeRoute else OnboardingRoute,
                        enterTransition = { fadeIn(tween(180, easing = FastOutSlowInEasing)) },
                        exitTransition = { fadeOut(tween(140, easing = FastOutSlowInEasing)) },
                        popEnterTransition = { fadeIn(tween(180, easing = FastOutSlowInEasing)) },
                        popExitTransition = { fadeOut(tween(140, easing = FastOutSlowInEasing)) }
                    ) {
                        composable<OnboardingRoute> {
                            val isDiscovering by viewModel.isDiscovering.collectAsStateWithLifecycle()
                            val discoveryResult by viewModel.discoveryResult.collectAsStateWithLifecycle()
                            val isSigningIn by viewModel.isSigningIn.collectAsStateWithLifecycle()
                            val signInFeedback by viewModel.signInFeedback.collectAsStateWithLifecycle()
                            val xiaomiAuthState by viewModel.xiaomiAuthState.collectAsStateWithLifecycle()
                            val longPollingState by viewModel.longPollingState.collectAsStateWithLifecycle()
                            val webAuthUrl by viewModel.webAuthUrl.collectAsStateWithLifecycle()
                            OnboardingScreen(
                                isDiscovering = isDiscovering,
                                discoveryResult = discoveryResult,
                                isSigningIn = isSigningIn,
                                signInFeedback = signInFeedback,
                                xiaomiAuthState = xiaomiAuthState,
                                longPollingState = longPollingState,
                                isDarkTheme = shellState.darkTheme,
                                webAuthUrl = webAuthUrl,
                                webAuthSeedCookies = if (webAuthUrl != null) viewModel.getWebAuthSeedCookies() else emptyList(),
                                isTraceVisible = traceVisible,
                                onStartBrowserSignIn = viewModel::startBrowserSignIn,
                                onCancelBrowserSignIn = { viewModel.cancelBrowserSignIn() },
                                onSignInXiaomi = viewModel::signInXiaomi,
                                onSubmitCaptcha = viewModel::submitXiaomiCaptcha,
                                onRefreshCaptcha = viewModel::refreshXiaomiCaptcha,
                                onSendTwoFactorTicket = viewModel::sendXiaomiTwoFactorTicket,
                                onVerifyTwoFactorTicket = viewModel::verifyXiaomiTwoFactorTicket,
                                onOpenWebAuth = viewModel::openXiaomiWebAuth,
                                onCloseWebAuth = viewModel::closeXiaomiWebAuth,
                                onCompleteWebAuth = viewModel::completeXiaomiWebAuth,
                                onDismissAuthChallenge = viewModel::dismissXiaomiAuthChallenge,
                                onOpenTrace = viewModel::openTraceSheet,
                                onDiscoverLan = viewModel::discoverCameras,
                                onCompleteLive = viewModel::completeOnboarding
                            )
                        }

                        composable<HomeRoute> {
                            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                            val homeSnapshotPaths by viewModel.homeSnapshotPaths.collectAsStateWithLifecycle()
                            val watchIsRunning by viewModel.surveillanceActiveFlow.collectAsStateWithLifecycle()
                            val bootGateOpen by com.example.core.data.BootGate.isOpenFlow.collectAsStateWithLifecycle()
                            val lastAlertPair by if (bootGateOpen) {
                                remember(viewModel) {
                                    viewModel.surveillanceStatus
                                        .map { Pair(it.lastAlertCameraId, it.lastAlertCaption) }
                                        .distinctUntilChanged()
                                }.collectAsStateWithLifecycle(initialValue = Pair(null, null))
                            } else {
                                remember { androidx.compose.runtime.mutableStateOf<Pair<String?, String?>>(Pair(null, null)) }
                            }
                            HomeScreen(
                                cameras = uiState.cameras,
                                snapshotPaths = homeSnapshotPaths,
                                watchIsRunning = watchIsRunning,
                                lastAlertCameraId = lastAlertPair.first,
                                lastAlertCaption = lastAlertPair.second,
                                getDecoderLadder = viewModel::getDecoderLadder,
                                onRegisterTextureView = viewModel::registerTextureView,
                                onEnsureSdOnly = viewModel::ensureHomeSdOnly,
                                onSnapshotCaptured = viewModel::captureHomeSnapshot,
                                onToggleMute = viewModel::toggleMute,
                                onRetryCamera = viewModel::reconnectCamera,
                                onOpenQuickView2K = { camId ->
                                    navController.navigate(QuickView2KRoute(camId, fromControl = false))
                                },
                                onOpenFullControl = { camId ->
                                    navController.navigate(CameraControlRoute(camId, initialTab = 0))
                                },
                                onOpenCameraDetect = { camId ->
                                    navController.navigate(CameraControlRoute(camId, initialTab = 1))
                                },
                                onToggleWatch = {
                                    if (watchIsRunning) viewModel.stopSurveillanceWatch()
                                    else viewModel.startSurveillanceWatch()
                                },
                                onOpenTrace = viewModel::openTraceSheet
                            )
                        }

                        composable<TimelineRoute> {
                            LaunchedEffect(Unit) { viewModel.ensureSecondaryFeaturesInitialized() }
                            val timelineShellFlow = remember(viewModel) {
                                viewModel.uiState
                                    .map { state ->
                                        Pair(
                                            state.prefs.stagingCapMb,
                                            state.cameras.map { cam ->
                                                cam.copy(
                                                    lastTimestampText = "",
                                                    telemetry = com.example.core.protocol.CameraTelemetry()
                                                )
                                            }
                                        )
                                    }
                                    .distinctUntilChanged()
                            }
                            val timelineShell by timelineShellFlow.collectAsStateWithLifecycle(
                                initialValue = Pair(
                                    viewModel.uiState.value.prefs.stagingCapMb,
                                    viewModel.uiState.value.cameras.map { cam ->
                                        cam.copy(
                                            lastTimestampText = "",
                                            telemetry = com.example.core.protocol.CameraTelemetry()
                                        )
                                    }
                                )
                            )
                            val clips by viewModel.clips.collectAsStateWithLifecycle()
                            val missingGaps by viewModel.missingGaps.collectAsStateWithLifecycle()
                            val downloadStates by viewModel.downloadStates.collectAsStateWithLifecycle()
                            val thumbnailPaths by viewModel.thumbnailPaths.collectAsStateWithLifecycle()
                            val stagingUsedMb by viewModel.stagingUsedMb.collectAsStateWithLifecycle()
                            val isTimelineSyncing by viewModel.isTimelineSyncing.collectAsStateWithLifecycle()
                            val timelineFeedback by viewModel.timelineFeedback.collectAsStateWithLifecycle()
                            val timelineTargetCameraDid by viewModel.timelineTargetCameraDid.collectAsStateWithLifecycle()
                            val survEvents by viewModel.surveillanceEvents.collectAsStateWithLifecycle()
                            TimelineScreen(
                                cameras = timelineShell.second,
                                clips = clips,
                                missingGaps = missingGaps,
                                downloadStates = downloadStates,
                                thumbnailPaths = thumbnailPaths,
                                stagingUsedMb = stagingUsedMb,
                                stagingCapMb = timelineShell.first,
                                isSyncing = isTimelineSyncing,
                                feedbackMessage = timelineFeedback,
                                surveillanceEvents = survEvents,
                                initialCameraDid = timelineTargetCameraDid,
                                onConsumedInitialCamera = { viewModel.setTimelineTargetCameraDid(null) },
                                onCancelActiveSync = viewModel::cancelActiveTimelineSync,
                                onSyncCameraTimeline = viewModel::syncTimelineForCamera,
                                onRequestThumbnail = viewModel::requestClipThumbnail,
                                onDownloadClip = { clip -> viewModel.downloadClipForPlayback(clip) },
                                onSaveClipsToPhone = viewModel::saveClipsToPhone,
                                onClearLocalCacheForClips = viewModel::clearLocalCacheForClips,
                                onClearAllLocalCache = viewModel::clearAllLocalCache,
                                onSaveSnapshot = viewModel::saveSnapshotFromClip,
                                onRequestPip = { camId ->
                                    viewModel.uiState.value.cameras.firstOrNull { it.id == camId }?.let { enterCameraPip(it) }
                                },
                                onDismissFeedback = viewModel::dismissTimelineFeedback,
                                onOpenSettings = viewModel::openSettings
                            )
                        }

                        composable<BackupRoute> {
                            LaunchedEffect(Unit) { viewModel.ensureSecondaryFeaturesInitialized() }
                            val backupShellFlow = remember(viewModel) {
                                viewModel.uiState
                                    .map { state ->
                                        Pair(
                                            state.prefs,
                                            state.cameras.map { cam ->
                                                cam.copy(
                                                    lastTimestampText = "",
                                                    telemetry = com.example.core.protocol.CameraTelemetry()
                                                )
                                            }
                                        )
                                    }
                                    .distinctUntilChanged()
                            }
                            val backupShell by backupShellFlow.collectAsStateWithLifecycle(
                                initialValue = Pair(
                                    viewModel.uiState.value.prefs,
                                    viewModel.uiState.value.cameras.map { cam ->
                                        cam.copy(
                                            lastTimestampText = "",
                                            telemetry = com.example.core.protocol.CameraTelemetry()
                                        )
                                    }
                                )
                            )
                            val vaultState by viewModel.telegramVaultState.collectAsStateWithLifecycle()
                            val tgHealth by viewModel.telegramHealth.collectAsStateWithLifecycle()
                            val activeBackup by viewModel.telegramActiveBackup.collectAsStateWithLifecycle()
                            val recentActivity by viewModel.telegramRecentActivity.collectAsStateWithLifecycle()
                            val smokeReport by viewModel.telegramSmokeTestReport.collectAsStateWithLifecycle()
                            BackupScreen(
                                prefs = backupShell.first,
                                cameras = backupShell.second,
                                vaultState = vaultState,
                                health = tgHealth,
                                activeBackup = activeBackup,
                                recentActivity = recentActivity,
                                smokeTestReport = smokeReport,
                                onVerifyBotToken = viewModel::verifyTelegramBotToken,
                                onAutoDetectGroups = viewModel::autoDetectTelegramGroups,
                                onAuditGroup = viewModel::auditTelegramGroup,
                                onAutoCreateTopics = viewModel::autoCreateTelegramTopics,
                                onRecoverManifest = viewModel::recoverTelegramManifest,
                                onCompleteSetup = viewModel::completeTelegramSetup,
                                onStartBackupNow = viewModel::startTelegramBackupNow,
                                onPauseBackup = viewModel::pauseTelegramBackup,
                                onResumeBackup = viewModel::resumeTelegramBackup,
                                onCancelBackup = viewModel::cancelTelegramBackup,
                                onClearStagingCache = viewModel::clearTelegramStagingCache,
                                onRunSmokeTest = viewModel::runTelegramSmokeTest,
                                onUpdateSettings = viewModel::updateTelegramVaultSettings,
                                onLogoutDisconnect = viewModel::logoutTelegramVault
                            )
                        }

                        composable<LabsRoute> {
                            LaunchedEffect(Unit) { viewModel.ensureSecondaryFeaturesInitialized() }
                            DisposableEffect(Unit) {
                                viewModel.startLabsTelemetryTicker()
                                onDispose { viewModel.stopLabsTelemetryTicker() }
                            }
                            val labsState by viewModel.labsUiState.collectAsStateWithLifecycle()
                            val rdtMsg by viewModel.rdtTestMessage.collectAsStateWithLifecycle()
                            val labsCamerasFlow = remember(viewModel) {
                                viewModel.uiState
                                    .map { state ->
                                        state.cameras.map { cam ->
                                            cam.copy(
                                                lastTimestampText = "",
                                                telemetry = com.example.core.protocol.CameraTelemetry()
                                            )
                                        }
                                    }
                                    .distinctUntilChanged()
                            }
                            val labsCameras by labsCamerasFlow.collectAsStateWithLifecycle(
                                initialValue = viewModel.uiState.value.cameras.map { cam ->
                                    cam.copy(
                                        lastTimestampText = "",
                                        telemetry = com.example.core.protocol.CameraTelemetry()
                                    )
                                }
                            )
                            LabsScreen(
                                labsState = labsState,
                                rdtTestMessage = rdtMsg,
                                cameras = labsCameras,
                                getDecoderLadder = viewModel::getDecoderLadder,
                                onRegisterTextureView = viewModel::registerTextureView,
                                onStartRun = viewModel::startLabsRun,
                                onStopRun = viewModel::stopLabsRun,
                                onToggleSubTest = viewModel::toggleLabsSubTest,
                                onToggleModuleAll = viewModel::toggleLabsModuleAll,
                                onToggleModuleExpand = viewModel::toggleLabsModuleExpand,
                                onSelectAllTests = viewModel::selectAllLabsTests,
                                onSetSoakDurationSec = viewModel::setLabsSoakDuration,
                                onSubmitManualPrompt = viewModel::submitLabsManualPrompt,
                                onToggleMuteChime = viewModel::setLabsMuteChime,
                                onCopyReport = {
                                    viewModel.copyLabsReportText { text ->
                                        val cm = getSystemService(android.content.ClipboardManager::class.java)
                                        cm?.setPrimaryClip(android.content.ClipData.newPlainText("MiCam Lab Report", text))
                                        android.widget.Toast.makeText(
                                            this@MainActivity,
                                            "Lab report copied to clipboard",
                                            android.widget.Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                },
                                onShareReportTxt = {
                                    viewModel.exportLabsReportTxt { txtFile ->
                                        runCatching {
                                            val shareIntent = LabReportExporter.buildShareIntent(this@MainActivity, txtFile)
                                            startActivity(Intent.createChooser(shareIntent, "Share MiCam Lab Report (.txt)"))
                                        }
                                    }
                                },
                                onTestRdtCommand = viewModel::testRdtCommand
                            )
                        }

                        composable<QuickView2KRoute> { entry ->
                            val args = entry.toRoute<QuickView2KRoute>()
                            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                            QuickView2KScreen(
                                cameras = uiState.cameras,
                                initialCameraId = args.cameraId,
                                isInPipMode = isInPipMode,
                                getDecoderLadder = viewModel::getDecoderLadder,
                                onEnter2K = viewModel::enter2KQuickView,
                                onToggleMute = viewModel::toggleMute,
                                onToggleQuality = viewModel::togglePipQuality,
                                onRetryCamera = viewModel::reconnectCamera,
                                onRequestPip = { cam -> enterCameraPip(cam) },
                                onOpenFullControl = { camId ->
                                    navController.navigate(CameraControlRoute(camId))
                                },
                                onBack = {
                                    viewModel.setActivePipCameraId(null)
                                    if (!args.fromControl) {
                                        viewModel.ensureHomeSdOnly()
                                    }
                                    navController.popBackStack()
                                }
                            )
                        }

                        composable<CameraControlRoute> { entry ->
                            LaunchedEffect(Unit) { viewModel.ensureSecondaryFeaturesInitialized() }
                            val args = entry.toRoute<CameraControlRoute>()
                            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                            val cam = uiState.cameras.firstOrNull { it.id == args.cameraId }
                            val miioProps by viewModel.miioProperties.collectAsStateWithLifecycle()
                            val mediaStatus by viewModel.mediaStatus.collectAsStateWithLifecycle()
                            val alarmState by viewModel.alarmState.collectAsStateWithLifecycle()
                            val modelStatus by viewModel.surveillanceModelStatus.collectAsStateWithLifecycle()
                            val survEvents by viewModel.surveillanceEvents.collectAsStateWithLifecycle()
                            val survSummaries by viewModel.surveillanceSummaries.collectAsStateWithLifecycle()
                            val qaMessages by viewModel.qaMessages.collectAsStateWithLifecycle()
                            val redFlags by viewModel.redFlags.collectAsStateWithLifecycle()
                            val isGeminiBusy by viewModel.isGeminiBusy.collectAsStateWithLifecycle()
                            val survFeedback by viewModel.surveillanceFeedback.collectAsStateWithLifecycle()
                            val watchRunningFlow = remember(viewModel) {
                                viewModel.surveillanceStatus.map { it.isRunning }.distinctUntilChanged()
                            }
                            val watchIsRunning by watchRunningFlow.collectAsStateWithLifecycle(initialValue = false)
                            val quotaSnap = remember(
                                uiState.prefs.geminiUsageCount,
                                uiState.prefs.geminiUsageWindowKey,
                                uiState.prefs.geminiDailyRpdCap,
                                uiState.prefs.geminiLastQuotaError
                            ) {
                                viewModel.getSurveillanceQuotaSnapshot()
                            }
                            val selectedPreset = remember(uiState.prefs.alarmPresetId) {
                                AlarmPreset.entries.firstOrNull { it.id == uiState.prefs.alarmPresetId }
                                    ?: AlarmPreset.KLAXON_HILO
                            }
                            CameraControlScreen(
                                camera = cam,
                                allCameras = uiState.cameras,
                                initialTab = args.initialTab,
                                prefs = uiState.prefs,
                                decoderLadder = cam?.let { viewModel.getDecoderLadder(it.id) },
                                miioProperties = miioProps,
                                mediaStatus = mediaStatus,
                                alarmState = alarmState,
                                alarmPreset = selectedPreset,
                                customAlarmFileName = uiState.prefs.customAlarmFileName,
                                customAlarmDurationSec = uiState.prefs.customAlarmDurationSec,
                                pttTapToTalk = uiState.prefs.pttTapToTalk,
                                watchIsRunning = watchIsRunning,
                                modelStatus = modelStatus,
                                liveOverlaysFlow = viewModel.liveSurveillanceOverlays,
                                verboseLogsFlow = viewModel.surveillanceVerboseLogs,
                                surveillanceEvents = survEvents,
                                surveillanceSummaries = survSummaries,
                                qaMessages = qaMessages,
                                redFlags = redFlags,
                                quotaSnapshot = quotaSnap,
                                isGeminiBusy = isGeminiBusy,
                                surveillanceFeedback = survFeedback,
                                onSetPttTapToTalk = viewModel::setPttTapToTalk,
                                onLoadProperties = viewModel::loadMiioProperties,
                                onToggleMute = viewModel::toggleMute,
                                onToggleQuality = viewModel::togglePipQuality,
                                onToggleTransport = viewModel::toggleTransport,
                                onRetryCamera = viewModel::reconnectCamera,
                                onSendPtz = viewModel::sendPtz,
                                onSendPtzHoldStep = viewModel::sendPtzStepAndAwaitSettle,
                                onTogglePtt = { start, camId -> viewModel.togglePtt(start, camId) },
                                onTriggerAlarm = viewModel::triggerBurglarAlarm,
                                onStopAlarm = viewModel::stopBurglarAlarm,
                                onSetAlarmPreset = viewModel::setAlarmPreset,
                                onImportCustomAlarmTone = viewModel::importCustomAlarmTone,
                                onPreviewAlarm = viewModel::previewAlarmOnPhone,
                                onStopAlarmPreview = viewModel::stopAlarmPreview,
                                onRemoveCustomAlarmTone = viewModel::removeCustomAlarmTone,
                                onRegisterTextureView = viewModel::registerTextureView,
                                onSwitchCamera = { targetId ->
                                    navController.navigate(CameraControlRoute(targetId, initialTab = args.initialTab)) {
                                        popUpTo(CameraControlRoute(args.cameraId, initialTab = args.initialTab)) { inclusive = true }
                                        launchSingleTop = true
                                    }
                                },
                                onEnterPip = { enterCameraPip(it) },
                                onSetForegroundLiveAi = viewModel::setForegroundLiveAi,
                                onClearVerboseLogs = viewModel::clearSurveillanceVerboseLogs,
                                onSelectModel = viewModel::selectSurveillanceModel,
                                onDownloadModel = viewModel::downloadSurveillanceModel,
                                onToggleShowBoxes = { v -> viewModel.updateSurveillancePrefs { it.copy(survShowBoxes = v) } },
                                onTestAndSaveKey = viewModel::testGeminiApiKey,
                                onRemoveKey = viewModel::removeGeminiApiKey,
                                onUpdateSurvPrefs = viewModel::updateSurveillancePrefs,
                                onGenerateCustomSummary = viewModel::generateCustomSurveillanceSummary,
                                onRefreshRedFlags = viewModel::refreshLocalRedFlags,
                                onAskQuestion = viewModel::askSurveillanceAi,
                                onAskAiVideo = viewModel::askAiAboutEventVideo,
                                onDeleteEvent = viewModel::deleteSurveillanceEvent,
                                onDismissFeedback = viewModel::dismissSurveillanceFeedback,
                                onOpenTimelineForCamera = { did ->
                                    viewModel.setTimelineTargetCameraDid(did)
                                    navController.navigate(TimelineRoute) {
                                        popUpTo(HomeRoute) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                },
                                onOpenQuickView2K = { camId ->
                                    navController.navigate(QuickView2KRoute(camId, fromControl = true))
                                },
                                onBack = { navController.popBackStack() }
                            )
                        }
                    }

                    // Floating 4-Tab Pill Nav Bar + detached Profile/Settings Avatar (hidden in PiP / QuickView / Onboarding)
                    if (selectedTab != null && !isInPipMode) {
                        val bootGateOpen by com.example.core.data.BootGate.isOpenFlow.collectAsStateWithLifecycle()
                        val hasAppUpdate by if (bootGateOpen) {
                            remember(viewModel) {
                                viewModel.updateState
                                    .map { it is com.example.core.updater.UpdateUiState.Available }
                                    .distinctUntilChanged()
                            }.collectAsStateWithLifecycle(initialValue = false)
                        } else {
                            remember { androidx.compose.runtime.mutableStateOf(false) }
                        }
                        FloatingPillNavBar(
                            selectedTab = selectedTab,
                            onSelectTab = { tab ->
                                if (tab != MiCamBottomTab.HOME) {
                                    com.example.core.data.BootGate.open("user_tab_tap")
                                }
                                val target: Any = when (tab) {
                                    MiCamBottomTab.HOME -> HomeRoute
                                    MiCamBottomTab.TIMELINE -> TimelineRoute
                                    MiCamBottomTab.BACKUP -> BackupRoute
                                    MiCamBottomTab.LABS -> LabsRoute
                                }
                                navController.navigate(target) {
                                    popUpTo(HomeRoute) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            onOpenSettings = viewModel::openSettings,
                            hasAppUpdate = hasAppUpdate,
                            modifier = Modifier.align(Alignment.BottomCenter)
                        )
                    }

                    // Dynamic Settings Window Overlay (deferred until opened)
                    if (settingsVisible && !isInPipMode) {
                        val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                        val cloudRefreshState by viewModel.manualCloudRefreshState.collectAsStateWithLifecycle()
                        val updateState by viewModel.updateState.collectAsStateWithLifecycle()
                        val isDiscovering by viewModel.isDiscovering.collectAsStateWithLifecycle()
                        val discoveryResult by viewModel.discoveryResult.collectAsStateWithLifecycle()
                        SettingsOverlay(
                            visible = true,
                            prefs = uiState.prefs,
                            cameras = uiState.cameras,
                            networkStatus = uiState.networkStatus,
                            isHardwareEncrypted = uiState.isHardwareEncrypted,
                            cloudRefreshState = cloudRefreshState,
                            isDiscoveringLan = isDiscovering,
                            lanDiscoveryResult = discoveryResult,
                            onDiscoverLan = viewModel::discoverCameras,
                            onRefreshCamerasFromCloud = viewModel::refreshCamerasFromCloudManual,
                            onClose = viewModel::closeSettings,
                            onSetDarkTheme = viewModel::setDarkTheme,
                            onSetAutoPip = viewModel::setAutoPip,
                            onSetRetentionMonths = viewModel::setRetentionMonths,
                            onSetUploadOrder = viewModel::setUploadOrder,
                            onSetRdt5Thumb = viewModel::setRdt5ThumbEnabled,
                            onSetStagingCapMb = viewModel::setStagingCapMb,
                            onSetMediaTier = viewModel::setMediaTierMode,
                            onSetDecoderMode = viewModel::setDecoderMode,
                            updateState = updateState,
                            onUpdateRepoSlug = { slug -> viewModel.updateUpdaterSettings(repoSlug = slug) },
                            onUpdateAutoCheck = { auto -> viewModel.updateUpdaterSettings(autoCheck = auto) },
                            onUpdatePat = { pat -> viewModel.updateUpdaterSettings(optionalPat = pat) },
                            onCheckForUpdates = { viewModel.checkForAppUpdates(isManual = true) },
                            onResetSkippedUpdates = viewModel::resetSkippedUpdates,
                            onSignOut = viewModel::signOut
                        )
                    }

                    // Stable In-App Updater opaque Material 3 bottom sheet (deferred behind BootGate)
                    val bootGateOpenForUpdater by com.example.core.data.BootGate.isOpenFlow.collectAsStateWithLifecycle()
                    if (!isInPipMode && bootGateOpenForUpdater) {
                        val updateState by viewModel.updateState.collectAsStateWithLifecycle()
                        com.example.core.updater.UpdateBottomSheet(
                            state = updateState,
                            onDismiss = viewModel::dismissUpdateSheet,
                            onSkipVersion = viewModel::skipUpdateVersion,
                            onStartDownload = viewModel::startUpdateDownload,
                            onInstallApk = viewModel::installVerifiedUpdate,
                            onGrantInstallPermission = viewModel::openUnknownSourcesSettings
                        )
                    }

                    // Live Copyable Connection Trace Debug Sheet (deferred until opened)
                    if (traceVisible && !isInPipMode) {
                        val traceEntries by viewModel.traceEntries.collectAsStateWithLifecycle()
                        ConnectionTraceSheet(
                            visible = true,
                            entries = traceEntries,
                            onClear = viewModel::clearTrace,
                            onDismiss = viewModel::closeTraceSheet
                        )
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        com.example.core.protocol.XiaomiLongPollingAuthClient.cancelSignedInNotification(this)
        jankStatsTracker?.setTrackingEnabled(true)
        viewModel.setAppResumed(true)
        if (pausedForBackground) {
            pausedForBackground = false
            viewModel.onAppForegrounded()
        }
    }

    override fun onStop() {
        super.onStop()
        jankStatsTracker?.setTrackingEnabled(false)
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode
        if (!inPip) {
            viewModel.setAppResumed(false)
        }
        if (!inPip && !isChangingConfigurations) {
            pausedForBackground = true
            viewModel.onAppBackgrounded(inPipMode = false)
        }
    }

    private val widgetLaunchDid = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    private val widgetQuickViewDid = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWidgetIntent(intent)
    }

    private fun handleWidgetIntent(intent: Intent?) {
        val openControl = intent?.getBooleanExtra(MiCamApp.EXTRA_OPEN_CONTROL, false) == true
        val openQuickView2K = intent?.getBooleanExtra(MiCamApp.EXTRA_OPEN_QUICK_VIEW_2K, false) == true
        val did = intent?.getStringExtra(MiCamApp.EXTRA_CAMERA_DID).orEmpty()
        val src = intent?.getStringExtra(MiCamApp.EXTRA_SOURCE)
        if (!src.isNullOrBlank()) {
            StartupPerfTracker.markLaunchSourceIfWarm(src, did.ifBlank { "all" })
        }
        if (openQuickView2K && did.isNotBlank()) {
            widgetQuickViewDid.value = did
        } else if (openControl && did.isNotBlank()) {
            widgetLaunchDid.value = did
        }
    }

    override fun onDestroy() {
        StartupPerfTracker.onDualReadyCallback = null
        jankStatsTracker?.release()
        jankStatsTracker = null
        runCatching { unregisterReceiver(pipReceiver) }
        super.onDestroy()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val state = viewModel.uiState.value
        val activeCamId = viewModel.activePipCameraId.value
        if (state.prefs.autoPipOnHome && activeCamId != null) {
            val cam = state.cameras.firstOrNull { it.id == activeCamId }
            if (cam != null) {
                enterCameraPip(cam)
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        viewModel.setInPipMode(isInPictureInPictureMode)
    }

    private fun enterCameraPip(camera: CameraDeviceState) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            viewModel.setActivePipCameraId(camera.id)
            runCatching {
                enterPictureInPictureMode(buildPipParams(camera))
            }
        }
    }

    private fun buildPipParams(camera: CameraDeviceState): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setSeamlessResizeEnabled(true)
        }

        val muteIntent = PendingIntent.getBroadcast(
            this,
            101,
            Intent(ACTION_PIP_MUTE).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val switchIntent = PendingIntent.getBroadcast(
            this,
            102,
            Intent(ACTION_PIP_SWITCH).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val qualityIntent = PendingIntent.getBroadcast(
            this,
            103,
            Intent(ACTION_PIP_QUALITY).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteTitle = if (camera.isMuted) getString(R.string.pip_action_unmute) else getString(R.string.pip_action_mute)
        val muteIconRes = if (camera.isMuted) android.R.drawable.ic_lock_silent_mode else android.R.drawable.ic_lock_silent_mode_off
        val qualityLabel = if (camera.activeQuality == StreamQuality.UHD_2K) "2K→360p" else "360p→2K"

        builder.setActions(
            listOf(
                RemoteAction(Icon.createWithResource(this, muteIconRes), muteTitle, muteTitle, muteIntent),
                RemoteAction(Icon.createWithResource(this, android.R.drawable.ic_popup_sync), getString(R.string.pip_action_switch), "Switch camera", switchIntent),
                RemoteAction(Icon.createWithResource(this, android.R.drawable.ic_menu_view), qualityLabel, "Toggle 360p/2K", qualityIntent)
            )
        )
        return builder.build()
    }

    companion object {
        const val ACTION_PIP_MUTE = "com.aistudio.micam.ACTION_PIP_MUTE"
        const val ACTION_PIP_SWITCH = "com.aistudio.micam.ACTION_PIP_SWITCH"
        const val ACTION_PIP_QUALITY = "com.aistudio.micam.ACTION_PIP_QUALITY"
    }
}

private data class RootShellState(
    val darkTheme: Boolean,
    val onboardingCompleted: Boolean,
    val initialized: Boolean
)
