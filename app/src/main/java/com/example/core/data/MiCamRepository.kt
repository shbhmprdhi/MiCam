package com.example.core.data

import android.graphics.Bitmap
import com.example.core.data.datastore.DecoderMode
import com.example.core.data.datastore.FastBootCache
import com.example.core.data.datastore.FastBootSnapshot
import com.example.core.data.datastore.MediaTierMode
import com.example.core.data.datastore.MiCamPreferences
import com.example.core.data.datastore.SecureCredentialsStore
import com.example.core.data.datastore.UploadOrder
import com.example.core.data.db.CameraEntity
import com.example.core.data.db.ClipLedgerEntity
import com.example.core.data.db.FgsRuntimeLedgerEntity
import com.example.core.data.db.MiCamDao
import com.example.core.data.db.MissingGapEntity
import com.example.core.data.db.PacerStateEntity
import com.example.core.data.db.PtzPresetEntity
import com.example.core.data.db.TopicEntity
import com.example.core.media.HevcDecoderLadder
import com.example.core.media.MediaPipelineController
import com.example.core.media.MediaPipelineStatus
import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.DiagnosticRunResult
import com.example.core.protocol.DiscoveryResult
import com.example.core.protocol.LongPollingAuthState
import com.example.core.protocol.LongPollingSession
import com.example.core.protocol.MiioSpecProperty
import com.example.core.protocol.RealXiaomiProtocolEngine
import com.example.core.protocol.StoredCameraCredentials
import com.example.core.protocol.StreamQuality
import com.example.core.protocol.TraceEntry
import com.example.core.protocol.TraceTag
import com.example.core.protocol.TransportMode
import com.example.core.protocol.XiaomiAuthState
import com.example.core.protocol.XiaomiCloudAuthClient
import com.example.core.protocol.XiaomiLongPollingAuthClient
import com.example.core.protocol.XiaomiSession
import com.example.core.rdt.RdtRetrievalEngine
import android.net.Uri
import com.example.core.stream.AlarmPreset
import com.example.core.stream.CustomAlarmToneInfo
import com.example.core.stream.CustomAlarmToneProcessor
import com.example.core.stream.StreamEngine
import com.example.core.protocol.BurglarAlarmState
import android.view.TextureView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

class MiCamRepository(
    private val daoProvider: () -> MiCamDao,
    private val credentialsStore: SecureCredentialsStore,
    private val networkMonitor: NetworkMonitor,
    private val mediaPipelineProvider: () -> MediaPipelineController,
    private val galleryManagerProvider: () -> RdtGalleryManager,
    private val fastBootCache: FastBootCache,
    private val appContextProvider: (() -> android.content.Context)? = null,
    private val surveillanceDaoProvider: (() -> com.example.core.data.db.SurveillanceDao)? = null,
    private val bootTicketsStore: com.example.core.data.datastore.BootTicketsStore? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val booted = AtomicBoolean(false)
    private val secondaryInitialized = AtomicBoolean(false)

    // Strictly lazy heavy subsystems — zero Room/Media3/RDT/OkHttp overhead on cold start
    private val dao: MiCamDao by lazy { daoProvider() }
    val mediaPipeline: MediaPipelineController by lazy { mediaPipelineProvider() }
    private val galleryManager: RdtGalleryManager by lazy { galleryManagerProvider() }
    val releaseUpdater: com.example.core.updater.GitHubReleaseUpdater? by lazy {
        appContextProvider?.invoke()?.let { ctx ->
            com.example.core.updater.GitHubReleaseUpdater(
                context = ctx.applicationContext,
                networkMonitor = networkMonitor,
                currentVersionCode = com.example.BuildConfig.VERSION_CODE.toLong(),
                currentVersionName = com.example.BuildConfig.VERSION_NAME
            )
        }
    }

    private val xiaomiAuthClient: XiaomiCloudAuthClient by lazy { XiaomiCloudAuthClient(networkMonitor) }
    private val longPollingAuthClient: XiaomiLongPollingAuthClient by lazy {
        XiaomiLongPollingAuthClient(networkMonitor, xiaomiAuthClient)
    }

    private val realEngine = RealXiaomiProtocolEngine(
        networkMonitor = networkMonitor,
        authClient = xiaomiAuthClient,
        onCredentialsUpdated = { updatedCreds ->
            credentialsStore.update { prev ->
                bootTicketsStore?.saveAtomic(prev.onboardingCompleted, updatedCreds)
                prev.copy(storedCameras = updatedCreds).also {
                    fastBootCache.writeFromPreferences(it)
                }
            }
        },
        onSessionUpdated = { updatedSession ->
            credentialsStore.update { prev ->
                prev.copy(
                    xiaomiAuthToken = updatedSession.serviceToken,
                    xiaomiSsecurity = updatedSession.ssecurity,
                    xiaomiPassToken = updatedSession.passToken.ifBlank { prev.xiaomiPassToken },
                    xiaomiCUserId = updatedSession.cUserId.ifBlank { prev.xiaomiCUserId },
                    xiaomiRegion = updatedSession.region.ifBlank { prev.xiaomiRegion }
                ).also {
                    fastBootCache.writeFromPreferences(it)
                }
            }
        }
    )

    val streamEngine: StreamEngine = StreamEngine(realEngine)

    private val rdtGallery: RdtGalleryController by lazy {
        RdtGalleryController(
            dao = dao,
            realEngine = realEngine,
            galleryManager = galleryManager,
            preferencesFlow = preferences
        )
    }

    val rdtEngine: RdtRetrievalEngine by lazy {
        RdtRetrievalEngine { rdtGallery }
    }

    // Non-sensitive instant UI snapshot (zero Tink / Room cost)
    val fastBootSnapshot: FastBootSnapshot = fastBootCache.readFast()

    private val _homeSnapshotPaths = MutableStateFlow(
        fastBootSnapshot.cameras
            .mapNotNull { cam -> cam.lastSnapshotPath?.let { cam.id to it } }
            .toMap()
    )
    val homeSnapshotPaths: StateFlow<Map<String, String>> = _homeSnapshotPaths.asStateFlow()

    // Defer Tink DataStore access cleanly onto Dispatchers.IO after prewarm()
    val preferences: Flow<MiCamPreferences> = flow {
        val initial = credentialsStore.prewarm()
        emit(initial)
        emitAll(credentialsStore.preferences)
    }.flowOn(Dispatchers.IO)

    val networkStatus: StateFlow<NetworkStatus> = networkMonitor.status
    val cameraStates: StateFlow<List<CameraDeviceState>> = streamEngine.cameraStates
    val alarmState: StateFlow<BurglarAlarmState> = streamEngine.alarmState
    val traceEntries: StateFlow<List<TraceEntry>> = ConnectionTraceLog.entries

    // Lazily backed Room & Media flows (never opened until Timeline/Backup/Labs is visited)
    val topics: Flow<List<TopicEntity>> by lazy { dao.observeTopics() }
    val clips: Flow<List<ClipLedgerEntity>> by lazy { dao.observeClipLedger() }
    val missingGaps: Flow<List<MissingGapEntity>> by lazy { dao.observeMissingGaps() }
    val pacerState: Flow<PacerStateEntity?> by lazy { dao.observePacerState() }
    val fgsLedger: Flow<List<FgsRuntimeLedgerEntity>> by lazy { dao.observeFgsLedger() }
    val mediaStatus: StateFlow<MediaPipelineStatus> by lazy { mediaPipeline.status }
    val downloadStates: StateFlow<Map<String, ClipDownloadState>> by lazy { rdtGallery.downloadStates }
    val thumbnailPaths: StateFlow<Map<String, String>> by lazy { rdtGallery.thumbnailPaths }
    val stagingUsedMb: StateFlow<Float> by lazy { rdtGallery.stagingUsedMb }
    val labsTestReports: StateFlow<Map<RdtLabTestKind, RdtLabTestReport>> by lazy { rdtGallery.labsTestReports }

    val isEncryptionActive: Boolean
        get() = credentialsStore.isHardwareEncrypted

    val appContext: android.content.Context?
        get() = appContextProvider?.invoke()

    val labsTelemetryCollector: com.example.core.labs.LabsTelemetryCollector? by lazy {
        appContextProvider?.invoke()?.let { com.example.core.labs.LabsTelemetryCollector(it) }
    }

    val telegramVaultStore: com.example.core.telegram.TelegramVaultStore by lazy {
        com.example.core.telegram.TelegramVaultStore(credentialsStore)
    }

    val telegramBotApiClient: com.example.core.telegram.TelegramBotApiClient by lazy {
        com.example.core.telegram.TelegramBotApiClient(
            upstreamNetworkProvider = { networkMonitor.status.value.upstreamNetwork }
        )
    }

    val telegramVaultManager: com.example.core.telegram.TelegramVaultManager? by lazy {
        val ctx = appContextProvider?.invoke() ?: return@lazy null
        com.example.core.telegram.TelegramVaultManager(
            context = ctx,
            vaultStore = telegramVaultStore,
            apiClient = telegramBotApiClient,
            dao = dao,
            protocolEngine = realEngine,
            scope = scope
        )
    }

    // ---- Phone-only Home Surveillance & Free-Tier Gemini (strictly lazy) ----

    val geminiQuotaGuard: com.example.feature.surveillance.GeminiQuotaGuard by lazy {
        com.example.feature.surveillance.GeminiQuotaGuard()
    }

    val geminiFreeClient: com.example.core.ai.GeminiFreeClient by lazy {
        com.example.core.ai.GeminiFreeClient(
            upstreamNetworkProvider = { networkMonitor.status.value.upstreamNetwork }
        )
    }

    val surveillanceRepository: com.example.feature.surveillance.SurveillanceRepository? by lazy {
        val ctx = appContextProvider?.invoke() ?: return@lazy null
        val sDao = surveillanceDaoProvider?.invoke() ?: return@lazy null
        com.example.feature.surveillance.SurveillanceRepository(ctx, sDao, dao)
    }

    @Volatile
    private var surveillanceEngineInitialized: Boolean = false
    val isSurveillanceEngineInitialized: Boolean get() = surveillanceEngineInitialized

    private val _surveillanceActive = MutableStateFlow(false)
    val surveillanceActiveFlow: StateFlow<Boolean> = _surveillanceActive.asStateFlow()

    fun updateSurveillanceActive(active: Boolean) {
        _surveillanceActive.value = active
    }

    fun surveillanceEngineIfInitialized(): com.example.feature.surveillance.SurveillanceEngine? =
        if (surveillanceEngineInitialized) surveillanceEngine else null

    val surveillanceEngine: com.example.feature.surveillance.SurveillanceEngine? by lazy {
        val ctx = appContextProvider?.invoke() ?: return@lazy null
        val sRepo = surveillanceRepository ?: return@lazy null
        val detector = com.example.feature.surveillance.EfficientDetObjectDetector(
            context = ctx,
            upstreamNetworkProvider = { networkMonitor.status.value.upstreamNetwork }
        )
        scope.launch(Dispatchers.IO) {
            runCatching {
                val savedId = credentialsStore.prewarm().survModelId
                if (savedId != detector.currentModelId()) {
                    detector.selectModel(savedId)
                }
            }
        }
        val forwarder = com.example.feature.surveillance.SurveillanceTelegramForwarder(
            vaultStore = telegramVaultStore,
            upstreamNetworkProvider = { networkMonitor.status.value.upstreamNetwork },
            sharedRateLimiter = telegramBotApiClient.rateLimiter
        )
        val engine = com.example.feature.surveillance.SurveillanceEngine(
            context = ctx,
            streamEngine = streamEngine,
            repository = sRepo,
            detector = detector,
            geminiClient = geminiFreeClient,
            quotaGuard = geminiQuotaGuard,
            credentialsStore = credentialsStore,
            telegramForwarder = forwarder
        )
        surveillanceEngineInitialized = true
        engine
    }

    suspend fun currentPrefsSnapshot(): MiCamPreferences = credentialsStore.prewarm()

    suspend fun updatePreferences(transform: (MiCamPreferences) -> MiCamPreferences) {
        credentialsStore.update(transform)
    }

    fun createLabsTestRunner(
        jankFlow: StateFlow<com.example.core.labs.JankSnapshot>
    ): com.example.feature.labs.LabsTestRunner? {
        val ctx = appContextProvider?.invoke() ?: return null
        val collector = labsTelemetryCollector ?: return null
        return com.example.feature.labs.LabsTestRunner(
            context = ctx,
            realEngine = realEngine,
            streamEngine = streamEngine,
            networkMonitor = networkMonitor,
            telemetryCollector = collector,
            jankSnapshotFlow = jankFlow,
            telegramVaultManager = telegramVaultManager
        )
    }

    init {
        val initialDecoderMode = runCatching { DecoderMode.valueOf(fastBootSnapshot.decoderModeName) }
            .getOrDefault(DecoderMode.AUTO_HW_TO_SW)
        realEngine.setDecoderMode(initialDecoderMode)
        if (fastBootSnapshot.hasActiveSession && fastBootSnapshot.cameras.isNotEmpty()) {
            realEngine.seedFastBootCameras(fastBootSnapshot.cameras)
        }
    }

    fun getDecoderLadder(cameraId: String): HevcDecoderLadder =
        realEngine.getDecoderLadder(cameraId).also { ladder ->
            if (ladder.onCodecSelected == null) {
                ladder.onCodecSelected = { codecName -> fastBootCache.saveCachedDecoderName(codecName) }
            }
        }

    fun clearTrace() = ConnectionTraceLog.clear()

    fun exportAuthCookiesForWebView(): List<Pair<String, String>> =
        xiaomiAuthClient.exportCookiesForWebView()

    /**
     * Phase 0 ultra-fast boot using lean AES256-GCM Tink `boot_tickets` without opening full prefs,
     * Room, Telegram Vault, MediaPipe, or Gemini.
     */
    suspend fun bootFromLeanTickets(cameras: List<StoredCameraCredentials>) {
        if (!booted.compareAndSet(false, true)) return
        withContext(Dispatchers.IO) {
            realEngine.restorePersistedState(null, cameras)
            if (cameras.isNotEmpty()) {
                StartupPerfTracker.setExpectedCameraCount(cameras.size)
                ConnectionTraceLog.ok(
                    TraceTag.AUTH,
                    "Phase 0 lean boot (${cameras.size} cached cams via boot_tickets)"
                )
                realEngine.start()
            }
        }
    }

    private fun shouldPersistBootTickets(
        onboardingCompleted: Boolean,
        cameras: List<StoredCameraCredentials>
    ): Boolean {
        val store = bootTicketsStore ?: return false
        val cached = store.loadOrNull() ?: return true
        if (cached.onboardingCompleted != onboardingCompleted) return true
        if (cached.cameras.size != cameras.size) return true
        return cached.cameras != cameras
    }

    /**
     * Restores account session metadata after BootGate opens Phase 1 (keeps cloud auth strictly off cold boot).
     */
    suspend fun syncSessionAfterPhase1(prefs: MiCamPreferences) {
        withContext(Dispatchers.IO) {
            fastBootCache.writeFromPreferences(prefs)
            if (prefs.onboardingCompleted && prefs.storedCameras.isNotEmpty() &&
                shouldPersistBootTickets(true, prefs.storedCameras)
            ) {
                bootTicketsStore?.saveAtomic(true, prefs.storedCameras)
            }
            val restoredSession = if (prefs.xiaomiUserId.isNotBlank() && prefs.xiaomiAuthToken.isNotBlank()) {
                XiaomiSession(
                    userId = prefs.xiaomiUserId,
                    cUserId = prefs.xiaomiCUserId,
                    ssecurity = prefs.xiaomiSsecurity,
                    serviceToken = prefs.xiaomiAuthToken,
                    passToken = prefs.xiaomiPassToken,
                    deviceId = prefs.xiaomiDeviceId,
                    region = prefs.xiaomiRegion,
                    email = prefs.xiaomiEmail
                )
            } else null
            realEngine.setDecoderMode(prefs.decoderMode)
            if (restoredSession != null) {
                realEngine.attachSessionAndMergeCreds(restoredSession, prefs.storedCameras)
            }
        }
    }

    /**
     * Ensures a single requested camera (by `did` or normalized `id`) is dialed immediately
     * for `QuickPipActivity` or `WidgetLiveFeedService` without opening unrelated cameras or Phase 1 subsystems.
     */
    suspend fun ensureSingleCameraConnectedByDid(did: String, cachedCams: List<StoredCameraCredentials>) {
        withContext(Dispatchers.IO) {
            if (realEngine.cameraStates.value.isEmpty() && cachedCams.isNotEmpty()) {
                realEngine.restorePersistedState(null, cachedCams)
            }
            val match = realEngine.cameraStates.value.firstOrNull { it.did == did || it.id == did }
                ?: return@withContext
            if (match.connectionState != com.example.core.protocol.ConnectionState.LIVE &&
                match.connectionState != com.example.core.protocol.ConnectionState.RECONNECTING
            ) {
                realEngine.reconnectCamera(match.id)
            }
        }
    }

    /**
     * Called directly from Application.onCreate() IO coroutine once Tink + SoftAP wlan1 pre-warm complete.
     * Enforces Strict Zero-Cloud-on-Launch: NEVER calls device_list_page when cached cameras exist.
     */
    suspend fun bootFromPrewarmed(prefs: MiCamPreferences) {
        if (!booted.compareAndSet(false, true)) return

        withContext(Dispatchers.IO) {
            fastBootCache.writeFromPreferences(prefs)
            if (prefs.onboardingCompleted && prefs.storedCameras.isNotEmpty() &&
                shouldPersistBootTickets(true, prefs.storedCameras)
            ) {
                bootTicketsStore?.saveAtomic(true, prefs.storedCameras)
            }
            val restoredSession = if (prefs.xiaomiUserId.isNotBlank() && prefs.xiaomiAuthToken.isNotBlank()) {
                XiaomiSession(
                    userId = prefs.xiaomiUserId,
                    cUserId = prefs.xiaomiCUserId,
                    ssecurity = prefs.xiaomiSsecurity,
                    serviceToken = prefs.xiaomiAuthToken,
                    passToken = prefs.xiaomiPassToken,
                    deviceId = prefs.xiaomiDeviceId,
                    region = prefs.xiaomiRegion,
                    email = prefs.xiaomiEmail
                )
            } else null

            realEngine.setDecoderMode(prefs.decoderMode)
            realEngine.restorePersistedState(restoredSession, prefs.storedCameras)

            if (prefs.onboardingCompleted && prefs.storedCameras.isNotEmpty()) {
                StartupPerfTracker.setExpectedCameraCount(prefs.storedCameras.size)
                ConnectionTraceLog.ok(
                    TraceTag.AUTH,
                    "Zero-cloud local boot (${prefs.storedCameras.size} cached cams, skipping device_list_page)"
                )
                realEngine.start()
            } else if (prefs.onboardingCompleted) {
                ConnectionTraceLog.warn(
                    TraceTag.AUTH,
                    "Zero-cloud local boot: 0 cached cameras — use Settings → Refresh Cameras from Xiaomi Cloud"
                )
            }
        }
    }

    /**
     * Ensures idempotent boot if called by ViewModel before Application IO coroutine finishes.
     */
    suspend fun initialize() {
        val prefs = credentialsStore.prewarm()
        bootFromPrewarmed(prefs)
    }

    /**
     * Lazily starts Room seeding, MediaPipeline thermal monitor, and RDT staging calculation
     * only when a secondary screen (Timeline / Backup / Labs / Control) or post-boot task needs them.
     */
    fun ensureSecondaryFeaturesInitialized() {
        if (!secondaryInitialized.compareAndSet(false, true)) return
        scope.launch {
            mediaPipeline.startMonitoring()
            rdtGallery.refreshStagingUsage()
            seedDatabaseIfNeeded()
        }
    }

    suspend fun saveHomeSnapshot(cameraId: String, bitmap: Bitmap) {
        withContext(Dispatchers.IO) {
            val path = fastBootCache.saveSnapshotBitmap(cameraId, bitmap)
            if (path != null) {
                _homeSnapshotPaths.update { it + (cameraId to path) }
            }
        }
    }

    fun cloudRefreshCooldownRemainingSec(): Int =
        realEngine.cloudRefreshCooldownRemainingSec()

    suspend fun refreshCamerasFromCloudManual(): Result<String> =
        realEngine.refreshCamerasFromCloudManual()

    suspend fun completeOnboarding(
        email: String,
        botToken: String,
        chatId: String
    ) {
        credentialsStore.update { prev ->
            prev.copy(
                onboardingCompleted = true,
                xiaomiEmail = email.trim().ifBlank { prev.xiaomiEmail },
                telegramBotToken = botToken.trim(),
                telegramChatId = chatId.trim().ifBlank { "-100" },
                profileName = when {
                    email.isNotBlank() -> email.substringBefore("@").replace(".", " ").replaceFirstChar { c -> c.uppercase() }
                    prev.xiaomiEmail.isNotBlank() -> prev.xiaomiEmail.substringBefore("@").replace(".", " ").replaceFirstChar { c -> c.uppercase() }
                    else -> prev.profileName
                }
            ).also { fastBootCache.writeFromPreferences(it) }
        }
        ensureSecondaryFeaturesInitialized()
        dao.insertFgsEntry(
            FgsRuntimeLedgerEntity(
                startedAtMs = System.currentTimeMillis(),
                mode = "LIVE_LAN_SESSION"
            )
        )
        realEngine.start()
    }

    suspend fun signOut() {
        realEngine.clearSession()
        updateSurveillanceActive(false)
        bootTicketsStore?.clear()
        fastBootCache.clearOnSignOut()
        _homeSnapshotPaths.value = emptyMap()
        credentialsStore.update {
            it.copy(
                onboardingCompleted = false,
                xiaomiEmail = "",
                xiaomiUserId = "",
                xiaomiCUserId = "",
                xiaomiAuthToken = "",
                xiaomiSsecurity = "",
                xiaomiPassToken = "",
                xiaomiDeviceId = "",
                storedCameras = emptyList()
            )
        }
    }

    suspend fun setDarkTheme(enabled: Boolean) {
        fastBootCache.saveDarkTheme(enabled)
        credentialsStore.update { it.copy(darkTheme = enabled) }
    }

    suspend fun setAutoPip(enabled: Boolean) =
        credentialsStore.update { it.copy(autoPipOnHome = enabled) }

    suspend fun setRetentionMonths(months: Int) =
        credentialsStore.update { it.copy(retentionMonths = months) }

    suspend fun setUploadOrder(order: UploadOrder) =
        credentialsStore.update { it.copy(uploadOrder = order) }

    suspend fun setRdt5ThumbEnabled(enabled: Boolean) =
        credentialsStore.update { it.copy(rdt5ThumbEnabled = enabled) }

    suspend fun setStagingCapMb(capMb: Int) =
        credentialsStore.update { it.copy(stagingCapMb = capMb.coerceIn(512, 1024)) }

    suspend fun setMediaTierMode(mode: MediaTierMode) =
        credentialsStore.update { it.copy(mediaTierMode = mode) }

    suspend fun setAutoSyncTelegram(enabled: Boolean) =
        credentialsStore.update { it.copy(autoSyncTelegram = enabled) }

    suspend fun setDecoderMode(mode: DecoderMode) {
        fastBootCache.saveDecoderMode(mode)
        realEngine.setDecoderMode(mode)
        credentialsStore.update { it.copy(decoderMode = mode) }
    }

    suspend fun setPttTapToTalk(enabled: Boolean) =
        credentialsStore.update { it.copy(pttTapToTalk = enabled) }

    suspend fun setLabsMuteChime(muted: Boolean) =
        credentialsStore.update { it.copy(labsMuteChime = muted) }

    suspend fun setAlarmPreset(preset: AlarmPreset) =
        credentialsStore.update { it.copy(alarmPresetId = preset.id) }

    suspend fun importCustomAlarmTone(uri: Uri): Result<CustomAlarmToneInfo> {
        val ctx = appContextProvider?.invoke()
            ?: return Result.failure(IllegalStateException("App context unavailable"))
        val res = CustomAlarmToneProcessor.importAndConvert(ctx, uri)
        res.onSuccess { info ->
            credentialsStore.update {
                it.copy(
                    alarmPresetId = AlarmPreset.CUSTOM.id,
                    customAlarmFileName = info.fileName,
                    customAlarmDurationSec = info.durationSec
                )
            }
        }
        return res
    }

    suspend fun previewAlarmOnPhone(preset: AlarmPreset, durationSec: Int = 3) {
        val ctx = appContextProvider?.invoke() ?: return
        CustomAlarmToneProcessor.previewOnPhone(ctx, preset, durationSec)
    }

    fun stopAlarmPreview() {
        CustomAlarmToneProcessor.stopPhonePreview()
    }

    suspend fun removeCustomAlarmTone() {
        appContextProvider?.invoke()?.let { CustomAlarmToneProcessor.removeCustomTone(it) }
        credentialsStore.update {
            it.copy(
                alarmPresetId = if (it.alarmPresetId == AlarmPreset.CUSTOM.id) AlarmPreset.KLAXON_HILO.id else it.alarmPresetId,
                customAlarmFileName = "",
                customAlarmDurationSec = 0f
            )
        }
    }

    suspend fun startXiaomiAuth(email: String, password: String, captchaCode: String? = null): XiaomiAuthState {
        val state = xiaomiAuthClient.startLogin(email, password, captchaCode)
        handleAuthStateSideEffects(state)
        return state
    }

    suspend fun refreshXiaomiCaptcha(): XiaomiAuthState =
        xiaomiAuthClient.refreshCaptcha()

    suspend fun sendXiaomiTwoFactorTicket(flag: Int): XiaomiAuthState =
        xiaomiAuthClient.sendTwoFactorTicket(flag)

    suspend fun verifyXiaomiTwoFactorTicket(flag: Int, ticket: String): XiaomiAuthState {
        val state = xiaomiAuthClient.verifyTwoFactorTicket(flag, ticket)
        handleAuthStateSideEffects(state)
        return state
    }

    suspend fun completeXiaomiWebAuth(cookieHeader: String, userId: String, serviceToken: String): XiaomiAuthState {
        val state = xiaomiAuthClient.completeFromWebViewCookies(cookieHeader, userId, serviceToken)
        handleAuthStateSideEffects(state)
        return state
    }

    suspend fun createLongPollingSession(): Result<LongPollingSession> =
        longPollingAuthClient.createSession()

    suspend fun awaitLongPollingConfirmation(
        session: LongPollingSession,
        onCompleting: () -> Unit
    ): LongPollingAuthState {
        val result = longPollingAuthClient.awaitConfirmationAndAuthenticate(session, onCompleting)
        if (result is LongPollingAuthState.Authenticated) {
            handleAuthStateSideEffects(result.authState, autoEnterHome = true)
        }
        return result
    }

    fun cancelLongPolling() = longPollingAuthClient.cancelActivePoll()

    private suspend fun handleAuthStateSideEffects(
        state: XiaomiAuthState,
        autoEnterHome: Boolean = false
    ) {
        if (state is XiaomiAuthState.Authenticated) {
            val updatedCreds = realEngine.applyCloudDevices(state.session, state.devices)
            credentialsStore.update { prev ->
                prev.copy(
                    onboardingCompleted = if (autoEnterHome) true else prev.onboardingCompleted,
                    xiaomiEmail = state.session.email.ifBlank { prev.xiaomiEmail },
                    xiaomiUserId = state.session.userId,
                    xiaomiCUserId = state.session.cUserId,
                    xiaomiAuthToken = state.session.serviceToken,
                    xiaomiSsecurity = state.session.ssecurity,
                    xiaomiPassToken = state.session.passToken,
                    xiaomiDeviceId = state.session.deviceId,
                    xiaomiRegion = state.session.region,
                    storedCameras = updatedCreds,
                    profileName = if (state.session.email.isNotBlank()) {
                        state.session.email.substringBefore("@").replace(".", " ").replaceFirstChar { c -> c.uppercase() }
                    } else {
                        "Mi User ${state.session.userId.takeLast(4)}"
                    }
                ).also { fastBootCache.writeFromPreferences(it) }
            }
            if (autoEnterHome) {
                ensureSecondaryFeaturesInitialized()
                dao.insertFgsEntry(
                    FgsRuntimeLedgerEntity(
                        startedAtMs = System.currentTimeMillis(),
                        mode = "LIVE_LAN_SESSION"
                    )
                )
                StartupPerfTracker.setExpectedCameraCount(updatedCreds.size.coerceAtLeast(1))
                realEngine.start()
            }
        }
    }

    suspend fun discoverCamerasOnLan(): DiscoveryResult =
        realEngine.discoverCamerasOnLan()

    suspend fun setCameraMuted(cameraId: String, muted: Boolean) =
        realEngine.setCameraMuted(cameraId, muted)

    suspend fun requestStreamQuality(cameraId: String, quality: StreamQuality, warmHandoff: Boolean) =
        realEngine.requestStreamQuality(cameraId, quality, warmHandoff = false)

    fun registerTextureView(cameraId: String, textureView: TextureView?) =
        streamEngine.registerTextureView(cameraId, textureView)

    fun triggerBurglarAlarm(
        cameraId: String,
        durationSec: Int,
        preset: AlarmPreset = AlarmPreset.KLAXON_HILO,
        customLabel: String? = null
    ): Boolean {
        val customBytes = if (preset == AlarmPreset.CUSTOM) {
            appContextProvider?.invoke()?.let { CustomAlarmToneProcessor.readCachedPcmaBytes(it) }
        } else null
        return streamEngine.triggerBurglarAlarm(
            cameraId = cameraId,
            durationSec = durationSec,
            preset = preset,
            customPcmaBytes = customBytes,
            customLabel = customLabel
        )
    }

    fun stopBurglarAlarm(cameraId: String? = null) =
        streamEngine.stopBurglarAlarm(cameraId)

    suspend fun stopFeedsForNonFeedScreen(screenName: String) {
        if (secondaryInitialized.get()) {
            mediaPipeline.stopPtt()
        }
        streamEngine.stopFeedsForNonFeedScreen(screenName)
    }

    suspend fun resumeFeedsForFeedScreen() {
        realEngine.resumeFeedsForFeedScreen()
    }

    fun setAppResumed(resumed: Boolean) {
        streamEngine.setAppResumed(resumed)
    }

    suspend fun pauseStreamsForBackground() {
        if (secondaryInitialized.get()) {
            mediaPipeline.stopPtt()
        }
        streamEngine.setAppResumed(false)
        if (com.example.core.background.BackgroundActivityCoordinator.hasLiveStreamBackgroundModule() ||
            _surveillanceActive.value
        ) {
            ConnectionTraceLog.info(
                TraceTag.CS2,
                "App backgrounded while Watch/Widget active — keeping CS2 sockets & decoders alive"
            )
            return
        }
        realEngine.stop()
    }

    suspend fun resumeStreamsFromBackground() {
        streamEngine.setAppResumed(true)
        realEngine.start()
    }

    suspend fun sendPtz(cameraId: String, panDelta: Int, tiltDelta: Int) =
        realEngine.sendPtzCommand(cameraId, panDelta, tiltDelta)

    suspend fun sendPtzStepAndAwaitSettle(cameraId: String, panDelta: Int, tiltDelta: Int) =
        realEngine.sendPtzStepAndAwaitSettle(cameraId, panDelta, tiltDelta)

    fun observePtzPresets(cameraId: String): Flow<List<PtzPresetEntity>> =
        dao.observePtzPresets(cameraId)

    suspend fun savePtzPreset(
        cameraId: String,
        name: String,
        angle: Int,
        elevation: Int,
        isHome: Boolean
    ) {
        withContext(Dispatchers.IO) {
            if (isHome) {
                dao.clearHomePresetForCamera(cameraId)
            }
            val id = if (isHome) "${cameraId}_home" else "${cameraId}_${System.currentTimeMillis()}"
            dao.upsertPtzPreset(
                PtzPresetEntity(
                    id = id,
                    cameraId = cameraId,
                    name = name.trim().ifBlank { if (isHome) "Centre" else "Preset" },
                    angle = angle,
                    elevation = elevation,
                    isHome = isHome,
                    createdAtMs = System.currentTimeMillis()
                )
            )
        }
    }

    suspend fun deletePtzPreset(id: String) = withContext(Dispatchers.IO) {
        dao.deletePtzPreset(id)
    }

    fun moveToPtzPreset(cameraId: String, preset: PtzPresetEntity) {
        realEngine.moveToPtzTarget(cameraId, preset.angle, preset.elevation, preset.name)
    }

    fun cancelPtzPresetMove(cameraId: String) {
        realEngine.cancelPtzPresetMove(cameraId)
    }

    suspend fun toggleTransportMode(cameraId: String, mode: TransportMode) =
        realEngine.toggleTransportMode(cameraId, mode)

    suspend fun runDiagnostics(cameraId: String): DiagnosticRunResult =
        realEngine.runDiagnostics(cameraId)

    suspend fun reconnectCamera(cameraId: String) =
        realEngine.reconnectCamera(cameraId)

    suspend fun readMiioProperties(cameraId: String): List<MiioSpecProperty> =
        realEngine.readMiioProperties(cameraId)

    suspend fun triggerRdtAllowlistTest(cameraId: String, commandId: Int): Result<ByteArray> =
        realEngine.requestRdtCommand(cameraId, commandId)

    suspend fun syncRdt6Timeline(cameraId: String): Result<Int> {
        ensureSecondaryFeaturesInitialized()
        return rdtGallery.syncRdt6Timeline(cameraId, cameraStates.value)
    }

    suspend fun loadThumbnailIfNeeded(clip: ClipLedgerEntity) =
        rdtGallery.loadThumbnailIfNeeded(clip)

    suspend fun downloadClipRdt1(clip: ClipLedgerEntity): Result<java.io.File> =
        rdtGallery.downloadClipRdt1(clip)

    suspend fun saveClipsToPhone(clips: List<ClipLedgerEntity>): Result<Int> =
        rdtGallery.saveClipsToPhone(clips)

    suspend fun queueClipsForTelegram(clips: List<ClipLedgerEntity>): Int =
        rdtGallery.queueClipsForTelegram(clips)

    suspend fun clearLocalCacheForClips(clips: List<ClipLedgerEntity>): Float =
        rdtGallery.clearLocalCacheForClips(clips)

    suspend fun clearAllLocalCache(): Float =
        rdtGallery.clearAllLocalCache()

    suspend fun saveSnapshotFromClip(clip: ClipLedgerEntity, positionMs: Long): Result<String> =
        rdtGallery.saveSnapshotFromClip(clip, positionMs)

    suspend fun runRdt6AuditTest(cameraId: String): RdtLabTestReport {
        ensureSecondaryFeaturesInitialized()
        return rdtGallery.runRdt6AuditTest(cameraId, cameraStates.value)
    }

    suspend fun runRdt5PullTest(cameraId: String): RdtLabTestReport {
        ensureSecondaryFeaturesInitialized()
        return rdtGallery.runRdt5PullTest(cameraId, cameraStates.value)
    }

    suspend fun runRdt1PullAndAuditTest(cameraId: String): RdtLabTestReport {
        ensureSecondaryFeaturesInitialized()
        return rdtGallery.runRdt1PullAndAuditTest(cameraId, cameraStates.value)
    }

    suspend fun run2KSurfaceReplayTest(cameraId: String): RdtLabTestReport {
        ensureSecondaryFeaturesInitialized()
        return rdtGallery.run2KSurfaceReplayTest(cameraId)
    }

    fun startPtt(cameraId: String? = null) {
        ensureSecondaryFeaturesInitialized()
        if (!mediaPipeline.hasRecordAudioPermission()) {
            ConnectionTraceLog.warn(TraceTag.MEDIA, "PTT start aborted: RECORD_AUDIO permission missing")
            return
        }
        scope.launch {
            val started = realEngine.startPttSpeaker(cameraId)
            if (started) {
                val micStarted = mediaPipeline.startPtt(
                    onAlawFrame = { alaw160 -> realEngine.sendPttAlawFrame(alaw160) },
                    onStopped = { realEngine.stopPttSpeaker(cameraId) }
                )
                if (!micStarted) {
                    realEngine.stopPttSpeaker(cameraId)
                }
            }
        }
    }

    fun stopPtt(cameraId: String? = null) {
        // mediaPipeline.stopPtt() triggers onStopped -> realEngine.stopPttSpeaker once;
        // only call realEngine.stopPttSpeaker directly if mediaPipeline was never initialized.
        if (secondaryInitialized.get()) {
            mediaPipeline.stopPtt()
        } else {
            scope.launch { realEngine.stopPttSpeaker(cameraId) }
        }
    }

    fun refreshNetwork() = networkMonitor.refreshNow()

    private suspend fun seedDatabaseIfNeeded() {
        if (dao.countClips() == 0) {
            dao.upsertCameras(
                listOf(
                    CameraEntity(
                        id = "groundfloor",
                        displayName = "GroundFloor",
                        model = "chuangmi.camera.029b06",
                        firmware = "5.1.6_0500",
                        missVersion = "3.2.7.0",
                        vendor = "cs2",
                        lanIp = "Pending LAN",
                        nightMode = "Glimmer Color",
                        sdUsedGb = 0f,
                        sdTotalGb = 128f,
                        retentionDaysLeft = 0
                    ),
                    CameraEntity(
                        id = "mainfloor",
                        displayName = "MainFloor",
                        model = "chuangmi.camera.029b06",
                        firmware = "5.1.6_0500",
                        missVersion = "3.2.7.0",
                        vendor = "cs2",
                        lanIp = "Pending LAN",
                        nightMode = "IR Mono",
                        sdUsedGb = 0f,
                        sdTotalGb = 128f,
                        retentionDaysLeft = 0
                    )
                )
            )
            dao.upsertTopics(
                listOf(
                    TopicEntity(id = "general", name = "# General", threadId = 1L, cameraId = null),
                    TopicEntity(id = "groundfloor", name = "Ground Floor", threadId = 101L, cameraId = "groundfloor"),
                    TopicEntity(id = "mainfloor", name = "MainFloor", threadId = 102L, cameraId = "mainfloor")
                )
            )
            dao.upsertPacerState(
                PacerStateEntity(
                    lastUploadAtMs = 0L,
                    backoffSeconds = 0,
                    queuedBytesMb = 0f,
                    uploadedTodayMb = 0f
                )
            )
        }
    }

    fun launchBackground(block: suspend () -> Unit) {
        scope.launch { block() }
    }
}
