package com.example

import android.app.Application
import android.content.Intent
import androidx.work.Configuration
import com.example.core.data.BootGate
import com.example.core.data.MiCamRepository
import com.example.core.data.RdtGalleryManager
import com.example.core.data.StartupPerfTracker
import com.example.core.data.datastore.BootTicketsStore
import com.example.core.data.datastore.FastBootCache
import com.example.core.data.datastore.SecureCredentialsStore
import com.example.core.data.db.MiCamDatabase
import com.example.core.media.MediaPipelineController
import com.example.core.network.NetworkMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MiCamApp : Application(), Configuration.Provider {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Strictly lazy heavy subsystems — NEVER initialized on the main thread during cold start
    private val database: MiCamDatabase by lazy { MiCamDatabase.getInstance(this) }
    private val galleryManager: RdtGalleryManager by lazy { RdtGalleryManager(this) }
    private val mediaPipeline: MediaPipelineController by lazy { MediaPipelineController(this) }

    // Ultra-thin handles (zero disk I/O / Tink / Room on construction)
    val fastBootCache: FastBootCache by lazy { FastBootCache(this) }
    val bootTicketsStore: BootTicketsStore by lazy { BootTicketsStore(this) }
    private val credentialsStore: SecureCredentialsStore by lazy { SecureCredentialsStore(this) }
    val networkMonitor: NetworkMonitor by lazy { NetworkMonitor(this) }

    val repository: MiCamRepository by lazy {
        MiCamRepository(
            daoProvider = { database.micamDao() },
            surveillanceDaoProvider = { database.surveillanceDao() },
            credentialsStore = credentialsStore,
            bootTicketsStore = bootTicketsStore,
            networkMonitor = networkMonitor,
            mediaPipelineProvider = { mediaPipeline },
            galleryManagerProvider = { galleryManager },
            fastBootCache = fastBootCache,
            appContextProvider = { this }
        )
    }

    /**
     * On-demand WorkManager configuration (eager WorkManagerInitializer disabled in manifest).
     */
    override val workManagerConfiguration: Configuration
        get() {
            BootGate.auditWorkMgrInit()
            return Configuration.Builder()
                .setMinimumLoggingLevel(android.util.Log.INFO)
                .build()
        }

    override fun onCreate() {
        super.onCreate()
        StartupPerfTracker.markAppOnCreate(src = "launcher", tgt = "all", cold = true)

        val repo = repository

        // Phase 0: Parallel IO pre-warm of (1) lean AeadConfig boot_tickets & (2) live SoftAP wlan1.
        // Dials local CS2+TCP/MISS 360p immediately without waiting for MainActivity, Compose, or Room!
        appScope.launch {
            val ticketsDeferred = async(Dispatchers.IO) {
                val lean = bootTicketsStore.loadOrNull()
                if (lean != null && lean.onboardingCompleted && lean.cameras.isNotEmpty()) {
                    StartupPerfTracker.markTinkReady()
                    lean
                } else {
                    // First upgrade boot before lean file exists: fall back to full store & seed lean file.
                    val full = credentialsStore.prewarm()
                    if (full.onboardingCompleted && full.storedCameras.isNotEmpty()) {
                        bootTicketsStore.saveAtomic(full.onboardingCompleted, full.storedCameras)
                    }
                    StartupPerfTracker.markTinkReady()
                    null
                }
            }
            val wlanDeferred = async(Dispatchers.IO) {
                networkMonitor.prewarmSoftAp()
            }
            val leanTickets = ticketsDeferred.await()
            wlanDeferred.await()

            if (leanTickets != null) {
                repo.bootFromLeanTickets(leanTickets.cameras)
            } else {
                val prefs = credentialsStore.prewarm()
                repo.bootFromPrewarmed(prefs)
            }
            networkMonitor.start()
        }

        // Phase 1 safety timeout: open BootGate after 3.0s even if a camera is offline/hotspot off.
        appScope.launch {
            delay(PHASE1_SAFETY_TIMEOUT_MS)
            BootGate.open("timeout_3s")
        }

        // Phase 1 deferred staggered startup: waits strictly for BootGate.awaitPhase1()
        appScope.launch {
            BootGate.awaitPhase1()
            delay(80L)
            val fullPrefs = credentialsStore.prewarm()
            repo.syncSessionAfterPhase1(fullPrefs)
            delay(80L)
            repo.ensureSecondaryFeaturesInitialized()
            delay(80L)
            com.example.feature.widgets.MiCamWidgetProvider.refreshAllPassive(this@MiCamApp)
            delay(250L)
            repo.releaseUpdater?.let { updater ->
                updater.pruneCachedApks()
                if (fullPrefs.updaterAutoCheck && fullPrefs.updaterRepoSlug.isNotBlank()) {
                    updater.checkForUpdates(
                        repoSlug = fullPrefs.updaterRepoSlug,
                        channel = com.example.core.updater.UpdateChannel.fromStored(fullPrefs.updaterChannel),
                        skippedVersionCode = fullPrefs.updaterSkippedVersionCode,
                        cachedEtag = fullPrefs.updaterEtag,
                        optionalPat = fullPrefs.updaterPat,
                        isManual = false,
                        lastCheckMs = fullPrefs.updaterLastCheckMs,
                        onMetaUpdated = { newMs, newEtag ->
                            repo.updatePreferences { p ->
                                p.copy(updaterLastCheckMs = newMs, updaterEtag = newEtag)
                            }
                        }
                    )
                }
            }
        }
    }

    /**
     * Allows QuickPipActivity or WidgetLiveFeedService to guarantee a specific camera is dialing
     * over CS2+TCP using lean boot tickets without touching MainActivity, Room, or MediaPipe.
     */
    suspend fun ensureSingleCameraBootForWidget(did: String) {
        val lean = bootTicketsStore.loadOrNull()
        val cams = lean?.cameras ?: credentialsStore.prewarm().storedCameras
        networkMonitor.prewarmSoftAp()
        networkMonitor.start()
        repository.ensureSingleCameraConnectedByDid(did, cams)
    }

    companion object {
        private const val PHASE1_SAFETY_TIMEOUT_MS = 3_000L
        const val EXTRA_CAMERA_DID = "extra_camera_did"
        const val EXTRA_SOURCE = "extra_source"
        const val EXTRA_OPEN_CONTROL = "extra_open_control"
        const val EXTRA_OPEN_QUICK_VIEW_2K = "extra_open_quick_view_2k"

        fun createOpenControlIntent(context: android.content.Context, did: String, source: String = "widget_open"): Intent =
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_CAMERA_DID, did)
                putExtra(EXTRA_SOURCE, source)
                putExtra(EXTRA_OPEN_CONTROL, true)
            }

        fun createOpenQuickView2KIntent(context: android.content.Context, did: String, source: String = "widget_pip_expand"): Intent =
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_CAMERA_DID, did)
                putExtra(EXTRA_SOURCE, source)
                putExtra(EXTRA_OPEN_QUICK_VIEW_2K, true)
            }
    }
}
