package com.example.ui

import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.data.ClipDownloadState
import com.example.core.data.MiCamRepository
import com.example.core.data.RdtLabTestKind
import com.example.core.data.RdtLabTestReport
import com.example.core.data.datastore.DecoderMode
import com.example.core.data.datastore.MediaTierMode
import com.example.core.data.datastore.MiCamPreferences
import com.example.core.data.datastore.UploadOrder
import com.example.core.data.db.ClipLedgerEntity
import com.example.core.data.db.MissingGapEntity
import com.example.core.data.db.PacerStateEntity
import com.example.core.data.db.PtzPresetEntity
import com.example.core.data.db.TopicEntity
import kotlinx.coroutines.flow.Flow
import com.example.core.media.HevcDecoderLadder
import com.example.core.media.MediaPipelineStatus
import com.example.core.network.NetworkStatus
import android.net.Uri
import android.view.TextureView
import com.example.core.stream.AlarmPreset
import com.example.core.protocol.BurglarAlarmState
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.DiagnosticRunResult
import com.example.core.protocol.DiscoveryResult
import com.example.core.protocol.LongPollingAuthState
import com.example.core.protocol.MiioSpecProperty
import com.example.core.protocol.StreamQuality
import com.example.core.protocol.TraceEntry
import com.example.core.protocol.TransportMode
import com.example.core.protocol.XiaomiAuthState
import com.example.core.protocol.XiaomiCloudAuthClient
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.example.core.labs.JankSnapshot
import com.example.core.labs.LabModuleId
import com.example.core.labs.LabReportExporter
import com.example.core.labs.LabsCatalog
import com.example.core.labs.LabsUiState
import com.example.core.labs.ManualPromptResponse
import com.example.feature.labs.LabsTestRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class MiCamUiState(
    val prefs: MiCamPreferences = MiCamPreferences(),
    val cameras: List<CameraDeviceState> = emptyList(),
    val networkStatus: NetworkStatus = NetworkStatus(),
    val mediaStatus: MediaPipelineStatus = MediaPipelineStatus(),
    val topics: List<TopicEntity> = emptyList(),
    val clips: List<ClipLedgerEntity> = emptyList(),
    val missingGaps: List<MissingGapEntity> = emptyList(),
    val pacerState: PacerStateEntity? = null,
    val isHardwareEncrypted: Boolean = false,
    val initialized: Boolean = false
)

data class ManualCloudRefreshState(
    val isRefreshing: Boolean = false,
    val cooldownSec: Int = 0,
    val message: String? = null
)

class MiCamViewModel(
    private val repository: MiCamRepository
) : ViewModel() {

    private val fastBoot = repository.fastBootSnapshot

    /**
     * Strictly non-sensitive frame-1 boot flag so MainActivity routes straight to HomeRoute
     * with ZERO Onboarding flash while Tink decrypts in parallel on Dispatchers.IO.
     */
    val initialFastBootHasSession: Boolean = fastBoot.hasActiveSession

    private val _initialized = MutableStateFlow(false)

    // Core Home / Shell state — ZERO eager Room or MediaPipeline init on frame 1!
    val uiState: StateFlow<MiCamUiState> = combine(
        repository.preferences,
        repository.cameraStates,
        repository.networkStatus,
        _initialized
    ) { prefs, cams, net, init ->
        MiCamUiState(
            prefs = prefs,
            cameras = cams,
            networkStatus = net,
            isHardwareEncrypted = repository.isEncryptionActive,
            initialized = init
        )
    }.distinctUntilChanged().stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MiCamUiState(
            prefs = MiCamPreferences(
                onboardingCompleted = fastBoot.hasActiveSession,
                darkTheme = fastBoot.darkTheme,
                profileName = fastBoot.profileName
            ),
            cameras = repository.cameraStates.value
        )
    )

    // Strictly lazy flows for secondary screens (Timeline / Backup / Labs / Control)
    val clips: StateFlow<List<ClipLedgerEntity>> by lazy {
        repository.clips.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    }
    val topics: StateFlow<List<TopicEntity>> by lazy {
        repository.topics.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    }
    val missingGaps: StateFlow<List<MissingGapEntity>> by lazy {
        repository.missingGaps.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    }
    val pacerState: StateFlow<PacerStateEntity?> by lazy {
        repository.pacerState.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    }
    val mediaStatus: StateFlow<MediaPipelineStatus> by lazy { repository.mediaStatus }
    val homeSnapshotPaths: StateFlow<Map<String, String>> = repository.homeSnapshotPaths

    val alarmState: StateFlow<BurglarAlarmState> = repository.alarmState
    val traceEntries: StateFlow<List<TraceEntry>> = repository.traceEntries

    private val _timelineTargetCameraDid = MutableStateFlow<String?>(null)
    val timelineTargetCameraDid: StateFlow<String?> = _timelineTargetCameraDid.asStateFlow()

    private var timelineSyncJob: Job? = null
    private var lastScreenTag: String = "Home"

    private val _settingsVisible = MutableStateFlow(false)
    val settingsVisible: StateFlow<Boolean> = _settingsVisible.asStateFlow()

    private val _traceSheetVisible = MutableStateFlow(false)
    val traceSheetVisible: StateFlow<Boolean> = _traceSheetVisible.asStateFlow()

    private val _activePipCameraId = MutableStateFlow<String?>(null)
    val activePipCameraId: StateFlow<String?> = _activePipCameraId.asStateFlow()

    private val _isInPipMode = MutableStateFlow(false)
    val isInPipMode: StateFlow<Boolean> = _isInPipMode.asStateFlow()

    private val _discoveryResult = MutableStateFlow<DiscoveryResult?>(null)
    val discoveryResult: StateFlow<DiscoveryResult?> = _discoveryResult.asStateFlow()

    private val _isDiscovering = MutableStateFlow(false)
    val isDiscovering: StateFlow<Boolean> = _isDiscovering.asStateFlow()

    private val _signInFeedback = MutableStateFlow<String?>(null)
    val signInFeedback: StateFlow<String?> = _signInFeedback.asStateFlow()

    private val _isSigningIn = MutableStateFlow(false)
    val isSigningIn: StateFlow<Boolean> = _isSigningIn.asStateFlow()

    private val _xiaomiAuthState = MutableStateFlow<XiaomiAuthState>(XiaomiAuthState.Idle)
    val xiaomiAuthState: StateFlow<XiaomiAuthState> = _xiaomiAuthState.asStateFlow()

    private val _webAuthUrl = MutableStateFlow<String?>(null)
    val webAuthUrl: StateFlow<String?> = _webAuthUrl.asStateFlow()

    private val _longPollingState = MutableStateFlow<LongPollingAuthState>(LongPollingAuthState.Idle)
    val longPollingState: StateFlow<LongPollingAuthState> = _longPollingState.asStateFlow()

    private var longPollJob: Job? = null
    private var longPollTimerJob: Job? = null

    private var lastLoginEmail: String = ""
    private var lastLoginPassword: String = ""

    private val _diagnosticResult = MutableStateFlow<DiagnosticRunResult?>(null)
    val diagnosticResult: StateFlow<DiagnosticRunResult?> = _diagnosticResult.asStateFlow()

    private val _isRunningDiagnostics = MutableStateFlow(false)
    val isRunningDiagnostics: StateFlow<Boolean> = _isRunningDiagnostics.asStateFlow()

    private val _miioProperties = MutableStateFlow<List<MiioSpecProperty>>(emptyList())
    val miioProperties: StateFlow<List<MiioSpecProperty>> = _miioProperties.asStateFlow()

    private val _rdtTestMessage = MutableStateFlow<String?>(null)
    val rdtTestMessage: StateFlow<String?> = _rdtTestMessage.asStateFlow()

    val downloadStates: StateFlow<Map<String, ClipDownloadState>> by lazy { repository.downloadStates }
    val thumbnailPaths: StateFlow<Map<String, String>> by lazy { repository.thumbnailPaths }
    val stagingUsedMb: StateFlow<Float> by lazy { repository.stagingUsedMb }
    val labsTestReports: StateFlow<Map<RdtLabTestKind, RdtLabTestReport>> by lazy { repository.labsTestReports }

    private val _isTimelineSyncing = MutableStateFlow(false)
    val isTimelineSyncing: StateFlow<Boolean> = _isTimelineSyncing.asStateFlow()

    private val _timelineFeedback = MutableStateFlow<String?>(null)
    val timelineFeedback: StateFlow<String?> = _timelineFeedback.asStateFlow()

    private val _runningLabsTestKind = MutableStateFlow<RdtLabTestKind?>(null)
    val runningLabsTestKind: StateFlow<RdtLabTestKind?> = _runningLabsTestKind.asStateFlow()

    private val _manualCloudRefreshState = MutableStateFlow(ManualCloudRefreshState())
    val manualCloudRefreshState: StateFlow<ManualCloudRefreshState> = _manualCloudRefreshState.asStateFlow()
    private var cloudRefreshCooldownJob: Job? = null

    private val _jankSnapshot = MutableStateFlow(JankSnapshot())
    val jankSnapshot: StateFlow<JankSnapshot> = _jankSnapshot.asStateFlow()

    private val _labsUiState = MutableStateFlow(LabsUiState())
    val labsUiState: StateFlow<LabsUiState> = _labsUiState.asStateFlow()

    private var labsRunner: LabsTestRunner? = null
    private var labsRunJob: Job? = null
    private var labsTelemetryTickerJob: Job? = null

    init {
        viewModelScope.launch {
            repository.initialize()
            _initialized.value = true
        }
        viewModelScope.launch {
            repository.preferences.collect { prefs ->
                _labsUiState.update { it.copy(muteChime = prefs.labsMuteChime) }
            }
        }
    }

    fun ensureSecondaryFeaturesInitialized() {
        repository.ensureSecondaryFeaturesInitialized()
    }

    fun captureHomeSnapshot(cameraId: String, bitmap: Bitmap) {
        viewModelScope.launch {
            repository.saveHomeSnapshot(cameraId, bitmap)
        }
    }

    fun refreshCamerasFromCloudManual() {
        if (_manualCloudRefreshState.value.isRefreshing) return
        val remaining = repository.cloudRefreshCooldownRemainingSec()
        if (remaining > 0) {
            _manualCloudRefreshState.value = ManualCloudRefreshState(
                isRefreshing = false,
                cooldownSec = remaining,
                message = "Wait ${remaining}s before refreshing again."
            )
            startCloudCooldownTicker()
            return
        }
        viewModelScope.launch {
            _manualCloudRefreshState.value = ManualCloudRefreshState(isRefreshing = true, cooldownSec = 0, message = "Contacting Xiaomi Cloud…")
            val res = repository.refreshCamerasFromCloudManual()
            val cooldown = repository.cloudRefreshCooldownRemainingSec()
            _manualCloudRefreshState.value = ManualCloudRefreshState(
                isRefreshing = false,
                cooldownSec = cooldown,
                message = res.fold(
                    onSuccess = { it },
                    onFailure = { it.message ?: "Refresh failed" }
                )
            )
            if (cooldown > 0) startCloudCooldownTicker()
        }
    }

    private fun startCloudCooldownTicker() {
        cloudRefreshCooldownJob?.cancel()
        cloudRefreshCooldownJob = viewModelScope.launch {
            while (true) {
                val left = repository.cloudRefreshCooldownRemainingSec()
                _manualCloudRefreshState.value = _manualCloudRefreshState.value.copy(cooldownSec = left)
                if (left <= 0) break
                delay(1_000L)
            }
        }
    }

    fun getDecoderLadder(cameraId: String): HevcDecoderLadder =
        repository.getDecoderLadder(cameraId)

    fun registerTextureView(cameraId: String, textureView: TextureView?) =
        repository.registerTextureView(cameraId, textureView)

    fun triggerBurglarAlarm(cameraId: String, durationSec: Int) {
        val prefs = uiState.value.prefs
        val preset = AlarmPreset.entries.firstOrNull { it.id == prefs.alarmPresetId } ?: AlarmPreset.KLAXON_HILO
        repository.triggerBurglarAlarm(
            cameraId = cameraId,
            durationSec = durationSec,
            preset = preset,
            customLabel = prefs.customAlarmFileName.ifBlank { null }
        )
    }

    fun stopBurglarAlarm(cameraId: String? = null) {
        repository.stopBurglarAlarm(cameraId)
    }

    fun setAlarmPreset(preset: AlarmPreset) {
        viewModelScope.launch { repository.setAlarmPreset(preset) }
    }

    fun importCustomAlarmTone(uri: Uri, onResult: (Result<String>) -> Unit) {
        viewModelScope.launch {
            val res = repository.importCustomAlarmTone(uri)
            onResult(res.map { "Loaded ${it.fileName} (${"%.1f".format(it.durationSec)}s)" })
        }
    }

    fun previewAlarmOnPhone(preset: AlarmPreset) {
        viewModelScope.launch { repository.previewAlarmOnPhone(preset, durationSec = 3) }
    }

    fun stopAlarmPreview() {
        repository.stopAlarmPreview()
    }

    fun removeCustomAlarmTone() {
        viewModelScope.launch { repository.removeCustomAlarmTone() }
    }

    fun setTimelineTargetCameraDid(did: String?) {
        _timelineTargetCameraDid.value = did
    }

    /**
     * Stops live streams (TX 0x103) immediately when leaving feed screens for Timeline/Backup/Labs,
     * and resumes live feeds automatically when returning to Home/CameraControl/QuickView2K.
     */
    fun onScreenEntered(screenTag: String) {
        val prev = lastScreenTag
        lastScreenTag = screenTag
        val feedScreens = setOf("Home", "CameraControl", "QuickView2K", "Watch")
        val wasFeed = prev in feedScreens
        val isFeed = screenTag in feedScreens
        val watchActive = repository.surveillanceEngineIfInitialized()?.status?.value?.isRunning == true ||
            repository.surveillanceActiveFlow.value
        if (wasFeed && !isFeed && screenTag != "Onboarding") {
            if ((screenTag == "Labs" && _labsUiState.value.isRunning) || watchActive) {
                return
            }
            viewModelScope.launch {
                repository.stopFeedsForNonFeedScreen(screenTag)
            }
        } else if (!wasFeed && isFeed && prev != "Onboarding" && uiState.value.prefs.onboardingCompleted) {
            viewModelScope.launch {
                repository.resumeFeedsForFeedScreen()
            }
        }
    }

    fun openSettings() {
        _manualCloudRefreshState.value = _manualCloudRefreshState.value.copy(
            cooldownSec = repository.cloudRefreshCooldownRemainingSec()
        )
        _settingsVisible.value = true
    }
    fun closeSettings() { _settingsVisible.value = false }

    fun openTraceSheet() { _traceSheetVisible.value = true }
    fun closeTraceSheet() { _traceSheetVisible.value = false }
    fun clearTrace() { repository.clearTrace() }

    fun setInPipMode(inPip: Boolean) { _isInPipMode.value = inPip }
    fun setActivePipCameraId(id: String?) { _activePipCameraId.value = id }

    fun signInXiaomi(email: String, password: String) {
        lastLoginEmail = email
        lastLoginPassword = password
        viewModelScope.launch {
            _isSigningIn.value = true
            _signInFeedback.value = null
            _xiaomiAuthState.value = XiaomiAuthState.Loading("Contacting Xiaomi Passport…")
            val state = repository.startXiaomiAuth(email, password)
            applyAuthState(state)
            _isSigningIn.value = false
        }
    }

    fun submitXiaomiCaptcha(captchaCode: String) {
        viewModelScope.launch {
            _isSigningIn.value = true
            val state = repository.startXiaomiAuth(lastLoginEmail, lastLoginPassword, captchaCode)
            applyAuthState(state)
            _isSigningIn.value = false
        }
    }

    fun refreshXiaomiCaptcha() {
        viewModelScope.launch {
            _isSigningIn.value = true
            val state = repository.refreshXiaomiCaptcha()
            applyAuthState(state)
            _isSigningIn.value = false
        }
    }

    fun sendXiaomiTwoFactorTicket(flag: Int) {
        viewModelScope.launch {
            _isSigningIn.value = true
            val state = repository.sendXiaomiTwoFactorTicket(flag)
            applyAuthState(state)
            _isSigningIn.value = false
        }
    }

    fun verifyXiaomiTwoFactorTicket(flag: Int, ticket: String) {
        viewModelScope.launch {
            _isSigningIn.value = true
            val state = repository.verifyXiaomiTwoFactorTicket(flag, ticket)
            applyAuthState(state)
            _isSigningIn.value = false
        }
    }

    fun openXiaomiWebAuth(url: String = XiaomiCloudAuthClient.WEB_LOGIN_URL) {
        _webAuthUrl.value = url
    }

    fun getWebAuthSeedCookies(): List<Pair<String, String>> =
        repository.exportAuthCookiesForWebView()

    fun closeXiaomiWebAuth() {
        _webAuthUrl.value = null
    }

    fun completeXiaomiWebAuth(cookieHeader: String, userId: String, serviceToken: String) {
        _webAuthUrl.value = null
        viewModelScope.launch {
            _isSigningIn.value = true
            val state = repository.completeXiaomiWebAuth(cookieHeader, userId, serviceToken)
            applyAuthState(state)
            _isSigningIn.value = false
        }
    }

    fun startBrowserSignIn(onReadyToLaunch: (loginUrl: String) -> Unit) {
        cancelBrowserSignIn(resetState = false)
        _signInFeedback.value = null
        _longPollingState.value = LongPollingAuthState.CreatingSession
        longPollJob = viewModelScope.launch {
            val sessionResult = repository.createLongPollingSession()
            val session = sessionResult.getOrElse { err ->
                _longPollingState.value = LongPollingAuthState.Error(
                    err.message ?: "Could not create Xiaomi sign-in link."
                )
                return@launch
            }

            _longPollingState.value = LongPollingAuthState.WaitingForConfirmation(
                session = session,
                remainingSeconds = session.timeoutSeconds
            )
            onReadyToLaunch(session.loginUrl)

            // Start 1s countdown timer while long-polling runs concurrently
            longPollTimerJob = viewModelScope.launch {
                val deadlineMs = session.createdAtMs + session.timeoutSeconds * 1000L
                while (true) {
                    delay(1_000L)
                    val cur = _longPollingState.value
                    if (cur !is LongPollingAuthState.WaitingForConfirmation || cur.session.lpUrl != session.lpUrl) {
                        break
                    }
                    val left = ((deadlineMs - System.currentTimeMillis()) / 1000L).toInt().coerceAtLeast(0)
                    _longPollingState.value = cur.copy(remainingSeconds = left)
                    if (left <= 0) break
                }
            }

            val result = repository.awaitLongPollingConfirmation(
                session = session,
                onCompleting = {
                    val cur = _longPollingState.value
                    if (cur is LongPollingAuthState.WaitingForConfirmation) {
                        _longPollingState.value = cur.copy(
                            isCompleting = true,
                            statusText = "Completing sign-in with Xiaomi…"
                        )
                    }
                }
            )
            longPollTimerJob?.cancel()
            _longPollingState.value = result
            if (result is LongPollingAuthState.Authenticated) {
                repository.appContext?.let { ctx ->
                    com.example.core.protocol.XiaomiLongPollingAuthClient.bringAppToFrontAfterAuth(ctx)
                }
                applyAuthState(result.authState)
            }
        }
    }

    fun cancelBrowserSignIn(resetState: Boolean = true) {
        longPollTimerJob?.cancel()
        longPollTimerJob = null
        longPollJob?.cancel()
        longPollJob = null
        repository.cancelLongPolling()
        if (resetState) {
            _longPollingState.value = LongPollingAuthState.Idle
        }
    }

    fun dismissXiaomiAuthChallenge() {
        if (_xiaomiAuthState.value !is XiaomiAuthState.Authenticated) {
            _xiaomiAuthState.value = XiaomiAuthState.Idle
        }
    }

    override fun onCleared() {
        cloudRefreshCooldownJob?.cancel()
        labsTelemetryTickerJob?.cancel()
        labsRunJob?.cancel()
        cancelBrowserSignIn(resetState = false)
        super.onCleared()
    }

    private fun applyAuthState(state: XiaomiAuthState) {
        _xiaomiAuthState.value = state
        when (state) {
            is XiaomiAuthState.Authenticated -> {
                lastLoginPassword = ""
                _signInFeedback.value = state.message
            }
            is XiaomiAuthState.Error -> {
                lastLoginPassword = ""
                _signInFeedback.value = state.message
            }
            is XiaomiAuthState.CaptchaRequired -> _signInFeedback.value = state.message
            is XiaomiAuthState.TwoFactorRequired -> _signInFeedback.value = state.statusMessage
            else -> Unit
        }
    }

    fun discoverCameras() {
        viewModelScope.launch {
            _isDiscovering.value = true
            _discoveryResult.value = repository.discoverCamerasOnLan()
            _isDiscovering.value = false
        }
    }

    fun completeOnboarding(email: String, botToken: String, chatId: String) {
        viewModelScope.launch {
            repository.completeOnboarding(email, botToken, chatId)
        }
    }

    fun signOut() {
        _settingsVisible.value = false
        viewModelScope.launch { repository.signOut() }
    }

    fun setDarkTheme(enabled: Boolean) {
        viewModelScope.launch { repository.setDarkTheme(enabled) }
    }

    fun setAutoPip(enabled: Boolean) {
        viewModelScope.launch { repository.setAutoPip(enabled) }
    }

    fun setRetentionMonths(months: Int) {
        viewModelScope.launch { repository.setRetentionMonths(months) }
    }

    fun setUploadOrder(order: UploadOrder) {
        viewModelScope.launch { repository.setUploadOrder(order) }
    }

    fun setRdt5ThumbEnabled(enabled: Boolean) {
        viewModelScope.launch { repository.setRdt5ThumbEnabled(enabled) }
    }

    fun setStagingCapMb(capMb: Int) {
        viewModelScope.launch { repository.setStagingCapMb(capMb) }
    }

    fun setMediaTierMode(mode: MediaTierMode) {
        viewModelScope.launch { repository.setMediaTierMode(mode) }
    }

    fun setAutoSyncTelegram(enabled: Boolean) {
        viewModelScope.launch { repository.setAutoSyncTelegram(enabled) }
    }

    fun setDecoderMode(mode: DecoderMode) {
        viewModelScope.launch { repository.setDecoderMode(mode) }
    }

    fun setPttTapToTalk(enabled: Boolean) {
        viewModelScope.launch { repository.setPttTapToTalk(enabled) }
    }

    fun setLabsMuteChime(muted: Boolean) {
        _labsUiState.update { it.copy(muteChime = muted) }
        viewModelScope.launch { repository.setLabsMuteChime(muted) }
    }

    fun toggleMute(cameraId: String) {
        val current = uiState.value.cameras.firstOrNull { it.id == cameraId } ?: return
        viewModelScope.launch { repository.setCameraMuted(cameraId, !current.isMuted) }
    }

    fun ensureHomeSdOnly() {
        viewModelScope.launch {
            uiState.value.cameras.forEach { cam ->
                if (cam.activeQuality != StreamQuality.SD_360P || cam.warmHandoffSecondsLeft > 0) {
                    repository.requestStreamQuality(cam.id, StreamQuality.SD_360P, warmHandoff = false)
                }
            }
        }
    }

    fun enter2KQuickView(cameraId: String) {
        _activePipCameraId.value = cameraId
        viewModelScope.launch {
            repository.requestStreamQuality(cameraId, StreamQuality.UHD_2K, warmHandoff = false)
        }
    }

    fun togglePipQuality(cameraId: String) {
        val current = uiState.value.cameras.firstOrNull { it.id == cameraId } ?: return
        val next = if (current.activeQuality == StreamQuality.UHD_2K) StreamQuality.SD_360P else StreamQuality.UHD_2K
        viewModelScope.launch {
            repository.requestStreamQuality(cameraId, next, warmHandoff = false)
        }
    }

    fun switchActivePipCamera() {
        val cams = uiState.value.cameras
        if (cams.size < 2) return
        val currentIdx = cams.indexOfFirst { it.id == _activePipCameraId.value }.takeIf { it >= 0 } ?: 0
        val nextCam = cams[(currentIdx + 1) % cams.size]
        enter2KQuickView(nextCam.id)
    }

    fun sendPtz(cameraId: String, pan: Int, tilt: Int) {
        viewModelScope.launch { repository.sendPtz(cameraId, pan, tilt) }
    }

    suspend fun sendPtzStepAndAwaitSettle(cameraId: String, pan: Int, tilt: Int) =
        repository.sendPtzStepAndAwaitSettle(cameraId, pan, tilt)

    fun observePtzPresets(cameraId: String): Flow<List<PtzPresetEntity>> =
        repository.observePtzPresets(cameraId)

    fun savePtzPreset(cameraId: String, name: String, angle: Int, elevation: Int, isHome: Boolean) {
        viewModelScope.launch {
            repository.savePtzPreset(cameraId, name, angle, elevation, isHome)
        }
    }

    fun deletePtzPreset(id: String) {
        viewModelScope.launch { repository.deletePtzPreset(id) }
    }

    fun moveToPtzPreset(cameraId: String, preset: PtzPresetEntity) {
        repository.moveToPtzPreset(cameraId, preset)
    }

    fun cancelPtzPresetMove(cameraId: String) {
        repository.cancelPtzPresetMove(cameraId)
    }

    fun toggleTransport(cameraId: String) {
        val cam = uiState.value.cameras.firstOrNull { it.id == cameraId } ?: return
        val next = if (cam.transportMode == TransportMode.CS2_TCP) TransportMode.CS2_UDP else TransportMode.CS2_TCP
        viewModelScope.launch { repository.toggleTransportMode(cameraId, next) }
    }

    fun reconnectCamera(cameraId: String) {
        viewModelScope.launch { repository.reconnectCamera(cameraId) }
    }

    fun loadMiioProperties(cameraId: String) {
        viewModelScope.launch { _miioProperties.value = repository.readMiioProperties(cameraId) }
    }

    fun runLabsDiagnostics() {
        viewModelScope.launch {
            _isRunningDiagnostics.value = true
            val firstId = uiState.value.cameras.firstOrNull()?.id ?: "groundfloor"
            _diagnosticResult.value = repository.runDiagnostics(firstId)
            _isRunningDiagnostics.value = false
        }
    }

    fun testRdtCommand(commandId: Int) {
        viewModelScope.launch {
            val firstId = uiState.value.cameras.firstOrNull()?.id ?: "groundfloor"
            val result = repository.triggerRdtAllowlistTest(firstId, commandId)
            _rdtTestMessage.value = result.fold(
                onSuccess = { bytes -> "RDT $commandId allowed (${bytes.size} bytes)" },
                onFailure = { err -> "Blocked: ${err.message}" }
            )
        }
    }

    fun syncTimelineForCamera(cameraId: String) {
        timelineSyncJob?.cancel()
        timelineSyncJob = viewModelScope.launch {
            _isTimelineSyncing.value = true
            _timelineFeedback.value = null
            val res = repository.syncRdt6Timeline(cameraId)
            _timelineFeedback.value = res.fold(
                onSuccess = { count -> "Synced $count clip(s) from microSD" },
                onFailure = { err -> "Sync failed: ${err.message}" }
            )
            _isTimelineSyncing.value = false
        }
    }

    fun cancelActiveTimelineSync() {
        timelineSyncJob?.cancel()
        timelineSyncJob = null
        _isTimelineSyncing.value = false
    }

    fun requestClipThumbnail(clip: ClipLedgerEntity) {
        viewModelScope.launch { repository.loadThumbnailIfNeeded(clip) }
    }

    fun downloadClipForPlayback(clip: ClipLedgerEntity, onReady: (String) -> Unit = {}) {
        viewModelScope.launch {
            val res = repository.downloadClipRdt1(clip)
            res.onSuccess { file -> onReady(file.absolutePath) }
                .onFailure { err -> _timelineFeedback.value = "Download failed: ${err.message}" }
        }
    }

    fun saveClipsToPhone(clips: List<ClipLedgerEntity>) {
        viewModelScope.launch {
            val res = repository.saveClipsToPhone(clips)
            _timelineFeedback.value = res.fold(
                onSuccess = { count -> "Saved $count clip(s) to Downloads/MiCam Archives" },
                onFailure = { err -> err.message ?: "Save failed" }
            )
        }
    }

    fun queueClipsForTelegram(clips: List<ClipLedgerEntity>) {
        viewModelScope.launch {
            val count = repository.queueClipsForTelegram(clips)
            _timelineFeedback.value = "Queued $count clip(s) for Telegram backup"
        }
    }

    fun clearLocalCacheForClips(clips: List<ClipLedgerEntity>) {
        viewModelScope.launch {
            val freedMb = repository.clearLocalCacheForClips(clips)
            _timelineFeedback.value = "Freed ${"%.1f".format(freedMb)} MB local cache"
        }
    }

    fun clearAllLocalCache() {
        viewModelScope.launch {
            val freedMb = repository.clearAllLocalCache()
            _timelineFeedback.value = "Cleared ${"%.1f".format(freedMb)} MB local cache"
        }
    }

    fun saveSnapshotFromClip(clip: ClipLedgerEntity, positionMs: Long) {
        viewModelScope.launch {
            val res = repository.saveSnapshotFromClip(clip, positionMs)
            _timelineFeedback.value = res.fold(
                onSuccess = { "Snapshot saved to Downloads/MiCam Archives" },
                onFailure = { err -> "Snapshot failed: ${err.message}" }
            )
        }
    }

    fun dismissTimelineFeedback() { _timelineFeedback.value = null }

    fun updateJankSnapshot(snapshot: JankSnapshot) {
        _jankSnapshot.value = snapshot
    }

    fun startLabsTelemetryTicker() {
        if (labsTelemetryTickerJob?.isActive == true) return
        labsTelemetryTickerJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            var lastSample: com.example.core.labs.LabLiveTelemetry? = null
            while (true) {
                val collector = repository.labsTelemetryCollector
                if (collector != null) {
                    val sample = collector.sample(
                        cameras = repository.cameraStates.value,
                        network = repository.networkStatus.value,
                        jank = _jankSnapshot.value
                    )
                    if (sample != lastSample) {
                        lastSample = sample
                        _labsUiState.update { it.copy(liveTelemetry = sample) }
                    }
                }
                delay(1_000L)
            }
        }
    }

    fun stopLabsTelemetryTicker() {
        labsTelemetryTickerJob?.cancel()
        labsTelemetryTickerJob = null
    }

    fun toggleLabsSubTest(testId: String) {
        _labsUiState.update { state ->
            val next = if (testId in state.selectedTestIds) state.selectedTestIds - testId else state.selectedTestIds + testId
            state.copy(selectedTestIds = next)
        }
    }

    fun toggleLabsModuleAll(moduleId: LabModuleId, selectAll: Boolean) {
        val ids = LabsCatalog.testsForModule(moduleId).map { it.id }.toSet()
        _labsUiState.update { state ->
            val next = if (selectAll) state.selectedTestIds + ids else state.selectedTestIds - ids
            state.copy(selectedTestIds = next)
        }
    }

    fun toggleLabsModuleExpand(moduleId: LabModuleId) {
        _labsUiState.update { state ->
            val next = if (moduleId in state.expandedModules) state.expandedModules - moduleId else state.expandedModules + moduleId
            state.copy(expandedModules = next)
        }
    }

    fun selectAllLabsTests(selectAll: Boolean) {
        _labsUiState.update { state ->
            state.copy(selectedTestIds = if (selectAll) LabsCatalog.allTestIds else emptySet())
        }
    }

    fun setLabsSoakDuration(seconds: Int) {
        _labsUiState.update { it.copy(soakDurationSec = seconds.coerceIn(15, 300)) }
    }

    fun submitLabsManualPrompt(response: ManualPromptResponse) {
        labsRunner?.submitManualPromptResponse(response)
    }

    fun startLabsRun() {
        if (_labsUiState.value.isRunning) return
        val selected = _labsUiState.value.selectedTestIds
        if (selected.isEmpty()) return
        val runner = labsRunner ?: repository.createLabsTestRunner(_jankSnapshot).also { labsRunner = it } ?: return
        val soakSec = _labsUiState.value.soakDurationSec
        startLabsTelemetryTicker()

        val muteChime = _labsUiState.value.muteChime
        _labsUiState.update {
            it.copy(
                isRunning = true,
                resultsByTestId = emptyMap(),
                currentStepIndex = 0,
                totalSteps = selected.size,
                currentTestId = null,
                currentStatusLine = "Starting automated diagnostic run…",
                elapsedMs = 0L,
                manualPrompt = null,
                manualQueueIndex = 0,
                manualQueueTotal = 0,
                lastReport = null,
                lastReportText = null,
                lastExportPath = null,
                exportFeedback = null
            )
        }
        labsRunJob = viewModelScope.launch {
            val report = runner.runSelected(
                selectedTestIds = selected,
                soakDurationSec = soakSec,
                muteChime = muteChime,
                onProgress = { stepIdx, total, testId, statusLine, elapsedMs ->
                    _labsUiState.update {
                        it.copy(
                            currentStepIndex = stepIdx,
                            totalSteps = total,
                            currentTestId = testId,
                            currentStatusLine = statusLine,
                            elapsedMs = elapsedMs
                        )
                    }
                },
                onResultUpdated = { res ->
                    _labsUiState.update {
                        it.copy(resultsByTestId = it.resultsByTestId + (res.id to res))
                    }
                },
                onManualPrompt = { prompt, qIdx, qTotal ->
                    _labsUiState.update {
                        it.copy(
                            manualPrompt = prompt,
                            manualQueueIndex = qIdx,
                            manualQueueTotal = qTotal
                        )
                    }
                }
            )
            _labsUiState.update {
                it.copy(
                    isRunning = false,
                    currentTestId = null,
                    manualPrompt = null,
                    manualQueueIndex = 0,
                    manualQueueTotal = 0,
                    lastReport = report,
                    elapsedMs = report.durationMs,
                    currentStatusLine = if (report.aborted) {
                        "Run stopped (${report.passCount}P / ${report.failCount}F / ${report.inconclusiveCount}? / ${report.skippedCount}S)"
                    } else {
                        "Finished: ${report.passCount} PASS • ${report.failCount} FAIL • ${report.skippedCount} SKIP"
                    }
                )
            }
        }
    }

    fun stopLabsRun() {
        labsRunner?.cancelPendingPrompt()
        labsRunJob?.cancel()
        labsRunJob = null
        _labsUiState.update {
            it.copy(
                isRunning = false,
                currentTestId = null,
                manualPrompt = null,
                manualQueueIndex = 0,
                manualQueueTotal = 0,
                currentStatusLine = "Run stopped"
            )
        }
    }

    fun copyLabsReportText(onReadyToCopy: (String) -> Unit) {
        val report = _labsUiState.value.lastReport ?: return
        val existingText = _labsUiState.value.lastReportText
        if (!existingText.isNullOrBlank()) {
            _labsUiState.update { it.copy(exportFeedback = "Copied report (${existingText.length / 1024} KB)") }
            onReadyToCopy(existingText)
            return
        }
        val ctx = repository.appContext ?: return
        if (_labsUiState.value.isExporting) return
        _labsUiState.update { it.copy(isExporting = true, exportFeedback = "Preparing sanitised .txt report…") }
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    LabReportExporter.exportReportTxt(
                        context = ctx,
                        report = report,
                        cameras = repository.cameraStates.value,
                        network = repository.networkStatus.value,
                        events = com.example.core.protocol.ConnectionTraceLog.snapshotNow(),
                        telegramMetricsJson = repository.telegramVaultManager?.buildMetricsJsonForReport()
                    )
                }
            }
            res.onSuccess { (txtFile, text) ->
                _labsUiState.update {
                    it.copy(
                        isExporting = false,
                        lastExportPath = txtFile.absolutePath,
                        lastReportText = text,
                        exportFeedback = "Copied ${txtFile.name} (${txtFile.length() / 1024} KB)"
                    )
                }
                onReadyToCopy(text)
            }.onFailure { err ->
                _labsUiState.update {
                    it.copy(
                        isExporting = false,
                        exportFeedback = "Copy failed: ${err.message}"
                    )
                }
            }
        }
    }

    fun exportLabsReportTxt(onReadyToShare: (File) -> Unit) {
        val report = _labsUiState.value.lastReport ?: return
        val ctx = repository.appContext ?: return
        if (_labsUiState.value.isExporting) return
        _labsUiState.update { it.copy(isExporting = true, exportFeedback = "Building sanitised .txt report…") }
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    LabReportExporter.exportReportTxt(
                        context = ctx,
                        report = report,
                        cameras = repository.cameraStates.value,
                        network = repository.networkStatus.value,
                        events = com.example.core.protocol.ConnectionTraceLog.snapshotNow(),
                        telegramMetricsJson = repository.telegramVaultManager?.buildMetricsJsonForReport()
                    )
                }
            }
            res.onSuccess { (txtFile, text) ->
                _labsUiState.update {
                    it.copy(
                        isExporting = false,
                        lastExportPath = txtFile.absolutePath,
                        lastReportText = text,
                        exportFeedback = "Saved ${txtFile.name} (${txtFile.length() / 1024} KB)"
                    )
                }
                onReadyToShare(txtFile)
            }.onFailure { err ->
                _labsUiState.update {
                    it.copy(
                        isExporting = false,
                        exportFeedback = "Export failed: ${err.message}"
                    )
                }
            }
        }
    }

    // ---- Telegram Vault Flows & Actions ----

    val telegramVaultState: StateFlow<com.example.core.telegram.VaultState> by lazy {
        repository.telegramVaultManager?.vaultState
            ?: MutableStateFlow(com.example.core.telegram.VaultState.NOT_CONFIGURED)
    }

    val telegramHealth: StateFlow<com.example.core.telegram.TelegramHealthSnapshot> by lazy {
        repository.telegramVaultManager?.health
            ?: MutableStateFlow(com.example.core.telegram.TelegramHealthSnapshot())
    }

    val telegramActiveBackup: StateFlow<com.example.core.telegram.ActiveBackupProgress> by lazy {
        repository.telegramVaultManager?.activeBackup
            ?: MutableStateFlow(com.example.core.telegram.ActiveBackupProgress())
    }

    val telegramRecentActivity: StateFlow<List<com.example.core.telegram.RecentVaultActivity>> by lazy {
        repository.telegramVaultManager?.recentActivity
            ?: MutableStateFlow(emptyList())
    }

    val telegramSmokeTestReport: StateFlow<com.example.core.telegram.TelegramSmokeTestReport?> by lazy {
        repository.telegramVaultManager?.smokeTestReport
            ?: MutableStateFlow(null)
    }

    suspend fun verifyTelegramBotToken(token: String) =
        repository.telegramVaultManager?.verifyBotToken(token)
            ?: Result.failure(IllegalStateException("Vault manager unavailable"))

    suspend fun autoDetectTelegramGroups(token: String) =
        repository.telegramVaultManager?.autoDetectGroups(token)
            ?: Result.failure(IllegalStateException("Vault manager unavailable"))

    suspend fun auditTelegramGroup(token: String, chatId: String, botId: Long) =
        repository.telegramVaultManager?.auditGroup(token, chatId, botId)
            ?: Result.failure(IllegalStateException("Vault manager unavailable"))

    suspend fun autoCreateTelegramTopics(token: String, chatId: String, groundId: Long, mainId: Long) =
        repository.telegramVaultManager?.autoCreateMissingTopics(token, chatId, groundId, mainId)
            ?: Result.failure(IllegalStateException("Vault manager unavailable"))

    fun recoverTelegramManifest(pinnedText: String?) =
        repository.telegramVaultManager?.recoverTopicsFromPinnedText(pinnedText)

    suspend fun completeTelegramSetup(
        token: String,
        identity: com.example.core.telegram.BotIdentity,
        chatId: String,
        groundTopicId: Long,
        mainTopicId: Long,
        protectContent: Boolean,
        stagingCapMb: Int
    ) = repository.telegramVaultManager?.completeSetupAndPinCard(
        botToken = token,
        botIdentity = identity,
        chatId = chatId,
        topicGroundFloorId = groundTopicId,
        topicMainFloorId = mainTopicId,
        protectContent = protectContent,
        stagingCapMb = stagingCapMb
    ) ?: Result.failure(IllegalStateException("Vault manager unavailable"))

    fun startTelegramBackupNow() {
        repository.telegramVaultManager?.startBackupNow()
    }

    fun pauseTelegramBackup() {
        repository.telegramVaultManager?.pauseBackup()
    }

    fun resumeTelegramBackup() {
        repository.telegramVaultManager?.resumeBackup()
    }

    fun cancelTelegramBackup() {
        repository.telegramVaultManager?.cancelBackup()
    }

    fun clearTelegramStagingCache() {
        viewModelScope.launch {
            repository.telegramVaultManager?.clearStagingCache()
        }
    }

    fun runTelegramSmokeTest() {
        viewModelScope.launch {
            repository.telegramVaultManager?.runSmokeTest()
        }
    }

    fun updateTelegramVaultSettings(
        protectContent: Boolean?,
        stagingCapMb: Int?,
        autoSync: Boolean?,
        syncWindow: com.example.core.data.datastore.SyncWindow? = null
    ) {
        viewModelScope.launch {
            repository.telegramVaultManager?.updateVaultSettings(protectContent, stagingCapMb, autoSync, syncWindow)
        }
    }

    fun logoutTelegramVault(clearLocalBackupStatus: Boolean) {
        viewModelScope.launch {
            repository.telegramVaultManager?.logoutAndDisconnect(clearLocalBackupStatus)
        }
    }

    fun runLabsRdtTest(kind: RdtLabTestKind) {
        if (_runningLabsTestKind.value != null) return
        viewModelScope.launch {
            _runningLabsTestKind.value = kind
            val camId = uiState.value.cameras.firstOrNull { it.connectionState == com.example.core.protocol.ConnectionState.LIVE }?.id
                ?: uiState.value.cameras.firstOrNull()?.id
                ?: "groundfloor"
            val report = when (kind) {
                RdtLabTestKind.RDT6_AUDIT -> repository.runRdt6AuditTest(camId)
                RdtLabTestKind.RDT5_THUMB -> repository.runRdt5PullTest(camId)
                RdtLabTestKind.RDT1_CLIP -> repository.runRdt1PullAndAuditTest(camId)
                RdtLabTestKind.SURFACE_REPLAY_2K -> repository.run2KSurfaceReplayTest(camId)
            }
            _rdtTestMessage.value = "${report.kind.label}: ${report.summary}"
            _runningLabsTestKind.value = null
        }
    }

    fun togglePtt(start: Boolean, cameraId: String? = null) {
        if (start) {
            repository.startPtt(cameraId)
        } else {
            repository.stopPtt(cameraId)
        }
    }

    fun setAppResumed(resumed: Boolean) {
        repository.setAppResumed(resumed)
    }

    fun onAppBackgrounded(inPipMode: Boolean) {
        if (inPipMode) return
        viewModelScope.launch {
            repository.pauseStreamsForBackground()
        }
    }

    fun onAppForegrounded() {
        if (!uiState.value.prefs.onboardingCompleted) return
        viewModelScope.launch {
            repository.resumeStreamsFromBackground()
        }
    }

    fun refreshNetwork() = repository.refreshNetwork()

    // ---- Home Surveillance & Free-Tier Gemini Flows & Actions ----

    val surveillanceActiveFlow: StateFlow<Boolean> = repository.surveillanceActiveFlow

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val surveillanceStatus: StateFlow<com.example.feature.surveillance.SurveillanceEngineStatus> by lazy {
        kotlinx.coroutines.flow.combine(
            com.example.core.data.BootGate.isOpenFlow,
            repository.surveillanceActiveFlow
        ) { open, active -> open || active }
            .flatMapLatest { allowed ->
                if (!allowed) {
                    flowOf(com.example.feature.surveillance.SurveillanceEngineStatus())
                } else {
                    repository.surveillanceEngine?.status
                        ?: flowOf(com.example.feature.surveillance.SurveillanceEngineStatus())
                }
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = com.example.feature.surveillance.SurveillanceEngineStatus()
            )
    }

    val liveSurveillanceOverlays: StateFlow<Map<String, com.example.feature.surveillance.LiveOverlayState>> by lazy {
        repository.surveillanceEngine?.liveOverlays
            ?: MutableStateFlow(emptyMap())
    }

    val surveillanceVerboseLogs: StateFlow<List<com.example.feature.surveillance.VerboseDecisionEntry>> by lazy {
        repository.surveillanceEngine?.verboseLogs
            ?: MutableStateFlow(emptyList())
    }

    val surveillanceModelStatus: StateFlow<com.example.feature.surveillance.SurveillanceModelStatus> by lazy {
        repository.surveillanceEngine?.modelStatus
            ?: MutableStateFlow(com.example.feature.surveillance.SurveillanceModelStatus())
    }

    val surveillanceEvents: StateFlow<List<com.example.core.data.db.SurveillanceEventEntity>> by lazy {
        repository.surveillanceRepository?.recentEvents
            ?.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
            ?: MutableStateFlow(emptyList())
    }

    val surveillanceSummaries: StateFlow<List<com.example.core.data.db.SurveillanceSummaryEntity>> by lazy {
        repository.surveillanceRepository?.summaries
            ?.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
            ?: MutableStateFlow(emptyList())
    }

    private val _surveillanceFeedback = MutableStateFlow<String?>(null)
    val surveillanceFeedback: StateFlow<String?> = _surveillanceFeedback.asStateFlow()

    private val _isGeminiBusy = MutableStateFlow(false)
    val isGeminiBusy: StateFlow<Boolean> = _isGeminiBusy.asStateFlow()

    private val _qaMessages = MutableStateFlow<List<com.example.feature.surveillance.SurveillanceQaMessage>>(emptyList())
    val qaMessages: StateFlow<List<com.example.feature.surveillance.SurveillanceQaMessage>> = _qaMessages.asStateFlow()

    private val _redFlags = MutableStateFlow<List<com.example.feature.surveillance.RedFlagFinding>>(emptyList())
    val redFlags: StateFlow<List<com.example.feature.surveillance.RedFlagFinding>> = _redFlags.asStateFlow()

    fun dismissSurveillanceFeedback() {
        _surveillanceFeedback.value = null
    }

    fun startSurveillanceWatch() {
        val ctx = repository.appContext ?: return
        repository.updateSurveillanceActive(true)
        ensureSecondaryFeaturesInitialized()
        com.example.feature.surveillance.SurveillanceForegroundService.start(ctx)
    }

    fun stopSurveillanceWatch() {
        val ctx = repository.appContext ?: return
        repository.updateSurveillanceActive(false)
        com.example.feature.surveillance.SurveillanceForegroundService.stop(ctx)
    }

    fun setForegroundLiveAi(cameraId: String?, enabled: Boolean) {
        if (enabled) ensureSecondaryFeaturesInitialized()
        repository.surveillanceEngine?.setForegroundLiveAi(cameraId, enabled)
    }

    fun clearSurveillanceVerboseLogs() {
        repository.surveillanceEngine?.clearVerboseLogs()
    }

    fun selectSurveillanceModel(modelId: String) {
        val spec = com.example.feature.surveillance.DetectionModelCatalog.specFor(modelId)
        viewModelScope.launch {
            repository.updatePreferences { it.copy(survModelId = spec.id) }
            ensureSecondaryFeaturesInitialized()
            repository.surveillanceEngine?.detector?.selectModel(spec.id)
        }
    }

    fun downloadSurveillanceModel(modelId: String? = null) {
        ensureSecondaryFeaturesInitialized()
        val engine = repository.surveillanceEngine ?: return
        val targetId = modelId ?: engine.detector.currentModelId()
        val spec = com.example.feature.surveillance.DetectionModelCatalog.specFor(targetId)
        viewModelScope.launch {
            repository.updatePreferences { it.copy(survModelId = spec.id) }
            val res = engine.detector.downloadModelIfNeeded(spec.id)
            _surveillanceFeedback.value = res.fold(
                onSuccess = { "${spec.displayName} ready for on-device object detection" },
                onFailure = { "${spec.displayName} download failed: ${it.message}" }
            )
        }
    }

    fun deleteSurveillanceEvent(event: com.example.core.data.db.SurveillanceEventEntity) {
        viewModelScope.launch {
            repository.surveillanceRepository?.deleteEvent(event)
        }
    }

    fun updateSurveillancePrefs(transform: (MiCamPreferences) -> MiCamPreferences) {
        viewModelScope.launch {
            repository.updatePreferences(transform)
            val updated = repository.currentPrefsSnapshot()
            repository.appContext?.let { ctx ->
                com.example.feature.surveillance.SurveillanceDigestWorker.syncSchedules(
                    context = ctx,
                    hourlyEnabled = updated.geminiHourlyDigestEnabled,
                    dailyEnabled = updated.geminiDailyDigestEnabled,
                    dailyHourIst = updated.geminiDailyDigestHourIst,
                    dailyMinuteIst = updated.geminiDailyDigestMinuteIst
                )
            }
        }
    }

    fun testGeminiApiKey(candidateKey: String, model: String) {
        val trimmed = candidateKey.trim()
        if (trimmed.isBlank()) {
            _surveillanceFeedback.value = "Paste your Google AI Studio API key first."
            return
        }
        viewModelScope.launch {
            _isGeminiBusy.value = true
            val res = repository.geminiFreeClient.testKey(trimmed, model)
            _surveillanceFeedback.value = res.fold(
                onSuccess = { msg ->
                    repository.updatePreferences {
                        it.copy(
                            geminiApiKey = trimmed,
                            geminiModel = model,
                            geminiLastQuotaError = ""
                        )
                    }
                    msg
                },
                onFailure = { err ->
                    com.example.feature.surveillance.SurveillanceRedactor.sanitize(err.message ?: "Key check failed")
                }
            )
            _isGeminiBusy.value = false
        }
    }

    fun removeGeminiApiKey() {
        viewModelScope.launch {
            repository.updatePreferences {
                it.copy(
                    geminiApiKey = "",
                    geminiAutoTagEnabled = false,
                    geminiHourlyDigestEnabled = false,
                    geminiDailyDigestEnabled = false,
                    geminiLastQuotaError = ""
                )
            }
            repository.appContext?.let { ctx ->
                com.example.feature.surveillance.SurveillanceDigestWorker.syncSchedules(ctx, false, false, 21, 0)
            }
            _surveillanceFeedback.value = "Gemini API key wiped from encrypted vault."
        }
    }

    fun generateCustomSurveillanceSummary(startMs: Long, endMs: Long, cameraFilter: String) {
        val engine = repository.surveillanceEngine ?: return
        viewModelScope.launch {
            _isGeminiBusy.value = true
            val res = engine.generateCustomSummary(startMs, endMs, cameraFilter)
            _surveillanceFeedback.value = res.fold(
                onSuccess = { "Summary saved (${it.modelUsed})" },
                onFailure = { com.example.feature.surveillance.SurveillanceRedactor.sanitize(it.message ?: "Summary failed") }
            )
            _isGeminiBusy.value = false
        }
    }

    fun refreshLocalRedFlags() {
        val sRepo = repository.surveillanceRepository ?: return
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            _redFlags.value = sRepo.computeLocalRedFlags(now - 86_400_000L, now)
        }
    }

    fun askSurveillanceAi(question: String) {
        val trimmed = question.trim()
        if (trimmed.isBlank()) return
        val engine = repository.surveillanceEngine ?: return
        val sRepo = repository.surveillanceRepository ?: return

        val now = System.currentTimeMillis()
        _qaMessages.update {
            it + com.example.feature.surveillance.SurveillanceQaMessage(
                id = "u_$now",
                isUser = true,
                text = trimmed,
                timestampMs = now
            )
        }

        viewModelScope.launch {
            _isGeminiBusy.value = true
            // Deterministic local red flags surfaced FIRST (zero API calls needed)
            val flags = sRepo.computeLocalRedFlags(now - 86_400_000L, now)
            _redFlags.value = flags
            val flagsText = flags.joinToString("\n") { "- ${it.title}: ${it.detail}" }

            val prefs = repository.currentPrefsSnapshot()
            if (prefs.geminiApiKey.isBlank()) {
                _qaMessages.update {
                    it + com.example.feature.surveillance.SurveillanceQaMessage(
                        id = "a_${System.currentTimeMillis()}",
                        isUser = false,
                        text = buildString {
                            appendLine("No Gemini API key configured yet — showing local checks only:")
                            if (flags.isEmpty()) append("No suspicious local red flags in the last 24h.")
                            else append(flagsText)
                        },
                        timestampMs = System.currentTimeMillis()
                    )
                }
                _isGeminiBusy.value = false
                return@launch
            }

            val quotaCheck = engine.quotaGuard.canMakeRequest(
                prefs.geminiUsageCount,
                prefs.geminiUsageWindowKey,
                prefs.geminiDailyRpdCap,
                prefs.geminiMinSpacingSec,
                prefs.geminiLastQuotaError
            )
            if (quotaCheck is com.example.feature.surveillance.GeminiQuotaGuard.CheckResult.Denied) {
                _qaMessages.update {
                    it + com.example.feature.surveillance.SurveillanceQaMessage(
                        id = "a_${System.currentTimeMillis()}",
                        isUser = false,
                        text = "${quotaCheck.reason}\n\nLocal red flags:\n${flagsText.ifBlank { "None in last 24h." }}",
                        timestampMs = System.currentTimeMillis(),
                        isError = true
                    )
                }
                _isGeminiBusy.value = false
                return@launch
            }

            engine.quotaGuard.markRequestSent()
            val res = engine.geminiClient.runQaWithFunctionCalling(
                apiKey = prefs.geminiApiKey,
                model = prefs.geminiModel,
                userQuestion = trimmed,
                localRedFlagsText = flagsText,
                onQueryEvents = { args -> engine.queryEventsForTool(args) },
                onFetchSnapshots = { ids ->
                    val rows = sRepo.getEventsByIds(ids)
                    val meta = org.json.JSONObject().put("returned_count", rows.size)
                    val files = rows.mapNotNull { r -> r.snapshotPath.takeIf { it.isNotBlank() }?.let { File(it) } }
                    meta to files
                }
            )
            res.onSuccess { qa ->
                engine.recordGeminiUsageAttempt(qa.apiCallsMade.coerceAtLeast(1))
                _qaMessages.update {
                    it + com.example.feature.surveillance.SurveillanceQaMessage(
                        id = "a_${System.currentTimeMillis()}",
                        isUser = false,
                        text = qa.answerText,
                        timestampMs = System.currentTimeMillis(),
                        citedEventIds = qa.citedEventIds
                    )
                }
            }.onFailure { err ->
                if (err is com.example.core.ai.GeminiApiException && err.isRateLimited) {
                    engine.markGeminiQuotaExhausted429()
                }
                _qaMessages.update {
                    it + com.example.feature.surveillance.SurveillanceQaMessage(
                        id = "e_${System.currentTimeMillis()}",
                        isUser = false,
                        text = com.example.feature.surveillance.SurveillanceRedactor.sanitize(err.message ?: "Q&A request failed"),
                        timestampMs = System.currentTimeMillis(),
                        isError = true
                    )
                }
            }
            _isGeminiBusy.value = false
        }
    }

    fun askAiAboutEventVideo(event: com.example.core.data.db.SurveillanceEventEntity) {
        val engine = repository.surveillanceEngine ?: return
        val sRepo = repository.surveillanceRepository ?: return
        viewModelScope.launch {
            _isGeminiBusy.value = true
            val prefs = repository.currentPrefsSnapshot()
            if (prefs.geminiApiKey.isBlank()) {
                _surveillanceFeedback.value = "Add your Gemini API key in Watch Settings first."
                _isGeminiBusy.value = false
                return@launch
            }
            val quotaCheck = engine.quotaGuard.canMakeRequest(
                prefs.geminiUsageCount,
                prefs.geminiUsageWindowKey,
                prefs.geminiDailyRpdCap,
                prefs.geminiMinSpacingSec,
                prefs.geminiLastQuotaError
            )
            if (quotaCheck is com.example.feature.surveillance.GeminiQuotaGuard.CheckResult.Denied) {
                _surveillanceFeedback.value = quotaCheck.reason
                _isGeminiBusy.value = false
                return@launch
            }
            val cam = uiState.value.cameras.firstOrNull { it.did == event.cameraDid || it.id == event.cameraDid }
            val camId = cam?.id ?: "groundfloor"
            val clip = sRepo.findMatchingRdtClip(camId, event.timestampMs)
            if (clip == null) {
                _surveillanceFeedback.value = "No matching RDT 1 clip indexed yet — sync Timeline SD index first."
                _isGeminiBusy.value = false
                return@launch
            }
            val localFile = clip.localPath?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.exists() }
                ?: repository.downloadClipRdt1(clip).getOrElse { err ->
                    _surveillanceFeedback.value = "RDT 1 download failed: ${err.message}"
                    _isGeminiBusy.value = false
                    return@launch
                }
            if (localFile.length() >= com.example.core.ai.GeminiFreeClient.MAX_INLINE_VIDEO_BYTES) {
                _surveillanceFeedback.value = "Clip exceeds 20 MB Free-Tier inline video limit."
                _isGeminiBusy.value = false
                return@launch
            }
            engine.quotaGuard.markRequestSent()
            engine.recordGeminiUsageAttempt(1)
            val res = engine.geminiClient.inspectVideoClip(
                apiKey = prefs.geminiApiKey,
                model = prefs.geminiModel,
                mp4File = localFile,
                cameraName = cam?.displayName ?: camId
            )
            res.onSuccess { text ->
                sRepo.updateEventAiAnnotation(event.id, event.aiTag ?: event.label, "Video analyzed", event.aiSuspicious, text)
                _surveillanceFeedback.value = "Video analysis saved on event card."
            }.onFailure { err ->
                if (err is com.example.core.ai.GeminiApiException && err.isRateLimited) {
                    engine.markGeminiQuotaExhausted429()
                }
                _surveillanceFeedback.value = com.example.feature.surveillance.SurveillanceRedactor.sanitize(err.message ?: "Video check failed")
            }
            _isGeminiBusy.value = false
        }
    }

    fun getSurveillanceQuotaSnapshot(): com.example.feature.surveillance.GeminiQuotaGuard.QuotaSnapshot {
        val prefs = uiState.value.prefs
        return repository.geminiQuotaGuard.snapshot(
            storedCount = prefs.geminiUsageCount,
            storedWindowKey = prefs.geminiUsageWindowKey,
            dailyCap = prefs.geminiDailyRpdCap,
            minSpacingSec = prefs.geminiMinSpacingSec,
            lastQuotaError = prefs.geminiLastQuotaError
        )
    }

    // ---- Stable In-App Updater ----
    val updateState: StateFlow<com.example.core.updater.UpdateUiState> by lazy {
        repository.releaseUpdater?.state ?: MutableStateFlow(com.example.core.updater.UpdateUiState.Idle)
    }

    fun updateUpdaterSettings(
        repoSlug: String? = null,
        autoCheck: Boolean? = null,
        optionalPat: String? = null
    ) {
        viewModelScope.launch {
            repository.updatePreferences { p ->
                p.copy(
                    updaterRepoSlug = repoSlug?.trim() ?: p.updaterRepoSlug,
                    updaterAutoCheck = autoCheck ?: p.updaterAutoCheck,
                    updaterPat = optionalPat?.trim() ?: p.updaterPat,
                    updaterEtag = if (repoSlug != null && repoSlug.trim() != p.updaterRepoSlug) "" else p.updaterEtag
                )
            }
        }
    }

    fun checkForAppUpdates(isManual: Boolean = true) {
        val updater = repository.releaseUpdater ?: return
        viewModelScope.launch {
            val prefs = repository.currentPrefsSnapshot()
            updater.checkForUpdates(
                repoSlug = prefs.updaterRepoSlug,
                skippedVersionCode = prefs.updaterSkippedVersionCode,
                cachedEtag = prefs.updaterEtag,
                optionalPat = prefs.updaterPat,
                isManual = isManual,
                lastCheckMs = prefs.updaterLastCheckMs,
                onMetaUpdated = { newMs, newEtag ->
                    repository.updatePreferences { p ->
                        p.copy(updaterLastCheckMs = newMs, updaterEtag = newEtag)
                    }
                }
            )
        }
    }

    fun startUpdateDownload(candidate: com.example.core.updater.UpdateCandidate) {
        val updater = repository.releaseUpdater ?: return
        viewModelScope.launch {
            val prefs = repository.currentPrefsSnapshot()
            updater.downloadAndVerify(candidate, prefs.updaterPat)
        }
    }

    fun skipUpdateVersion(versionCode: Long) {
        viewModelScope.launch {
            repository.updatePreferences { it.copy(updaterSkippedVersionCode = versionCode) }
            repository.releaseUpdater?.dismissSheet()
        }
    }

    fun resetSkippedUpdates() {
        viewModelScope.launch {
            repository.updatePreferences { it.copy(updaterSkippedVersionCode = 0L, updaterEtag = "") }
        }
    }

    fun dismissUpdateSheet() {
        repository.releaseUpdater?.dismissSheet()
    }

    fun installVerifiedUpdate(apkPath: String) {
        repository.releaseUpdater?.launchInstallFromPath(apkPath)
    }

    fun openUnknownSourcesSettings() {
        val updater = repository.releaseUpdater ?: return
        val ctx = repository.appContext ?: return
        runCatching { ctx.startActivity(updater.buildManageUnknownSourcesIntent()) }
    }

    companion object {
        fun factory(repository: MiCamRepository): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return MiCamViewModel(repository) as T
                }
            }
    }
}
