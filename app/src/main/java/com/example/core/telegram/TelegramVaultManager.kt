package com.example.core.telegram

import android.content.Context
import android.media.MediaMetadataRetriever
import com.example.core.data.datastore.MiCamPreferences
import com.example.core.data.db.ClipLedgerEntity
import com.example.core.data.db.MiCamDao
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.RealXiaomiProtocolEngine
import com.example.core.protocol.TraceLevel
import com.example.core.protocol.TraceTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Orchestrates the secure private Telegram Vault:
 * - Interactive 4-step Bot API onboarding (strictly Bot API HTTPS, no MTProto)
 * - Low-allocation RDT 1 -> `filesDir/vault_staging/<Camera>/<YYYY-MM-DD>/<ts>.mp4.part` -> atomic `.mp4`
 *   with SHA-256 verification and configurable staging cap (default 512 MB, max 1024 MB)
 * - Single-lane upload loop with Android 16 UIDT scheduling, pause/resume/cancel,
 *   delete-only-after-`ok:true`+Room commit, and throttled pinned status card edits (<= 1 per 30s)
 * - Safe Logout / Disconnect + Telegram Smoke Test (reused by Labs `M5.4`)
 */
class TelegramVaultManager(
    private val context: Context,
    private val vaultStore: TelegramVaultStore,
    private val apiClient: TelegramBotApiClient,
    private val dao: MiCamDao,
    private val protocolEngine: RealXiaomiProtocolEngine,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val stagingRoot: File
        get() = File(context.filesDir, "vault_staging").apply { mkdirs() }

    private val uploadMutex = Mutex()
    private var lastStatusCardEditMs: Long = 0L
    @Volatile private var pauseRequested: Boolean = false
    @Volatile private var cancelRequested: Boolean = false
    private var foregroundBackupJob: Job? = null

    val vaultState: StateFlow<VaultState> = vaultStore.vaultStateFlow
        .stateIn(scope, SharingStarted.Eagerly, VaultState.NOT_CONFIGURED)

    private val _health = MutableStateFlow(TelegramHealthSnapshot())
    val health: StateFlow<TelegramHealthSnapshot> = _health.asStateFlow()

    private val _activeBackup = MutableStateFlow(ActiveBackupProgress())
    val activeBackup: StateFlow<ActiveBackupProgress> = _activeBackup.asStateFlow()

    private val _smokeTestReport = MutableStateFlow<TelegramSmokeTestReport?>(null)
    val smokeTestReport: StateFlow<TelegramSmokeTestReport?> = _smokeTestReport.asStateFlow()

    val recentActivity: StateFlow<List<RecentVaultActivity>> = dao.observeRecentUploadedClips(limit = 5)
        .map { clips ->
            clips.mapNotNull { clip ->
                val msgId = clip.telegramMessageId ?: return@mapNotNull null
                val chatId = clip.telegramChatId?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val threadId = clip.telegramThreadId ?: 1L
                RecentVaultActivity(
                    id = clip.id,
                    cameraName = clip.cameraName,
                    label = clip.timeLabel.ifBlank { clip.dateKey },
                    sizeMb = clip.sizeMb,
                    messageId = msgId,
                    threadId = threadId,
                    chatId = chatId,
                    deepLink = TelegramPayloadBuilder.buildMessageDeepLink(chatId, threadId, msgId)
                )
            }
        }
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        TelegramUploadJobService.attachManager(this)
        scope.launch { refreshHealthSnapshot() }
    }

    // ---- Setup Wizard APIs ----

    suspend fun verifyBotToken(rawToken: String): Result<Pair<BotIdentity, Long>> = runCatching {
        val token = rawToken.trim()
        require(TelegramRedactor.isValidTokenFormat(token)) {
            "Token format invalid. Copy the exact token from @BotFather (digits:key)."
        }
        apiClient.getMe(token)
    }

    suspend fun autoDetectGroups(rawToken: String): Result<List<DetectedGroupCandidate>> = runCatching {
        apiClient.getUpdates(rawToken.trim())
    }

    suspend fun auditGroup(rawToken: String, chatId: String, botId: Long): Result<ChatSecurityAudit> = runCatching {
        require(TelegramPayloadBuilder.isValidChatId(chatId)) {
            "Enter a valid supergroup chat ID starting with -100."
        }
        apiClient.auditGroup(rawToken.trim(), chatId.trim(), botId)
    }

    suspend fun autoCreateMissingTopics(
        rawToken: String,
        chatId: String,
        existingGroundFloorId: Long,
        existingMainFloorId: Long
    ): Result<Pair<Long, Long>> = runCatching {
        val token = rawToken.trim()
        val groundId = if (existingGroundFloorId > 1L) {
            existingGroundFloorId
        } else {
            apiClient.createForumTopic(token, chatId, "Ground Floor", ICON_COLOR_BLUE)
        }
        val mainId = if (existingMainFloorId > 1L) {
            existingMainFloorId
        } else {
            apiClient.createForumTopic(token, chatId, "Main Floor", ICON_COLOR_GREEN)
        }
        groundId to mainId
    }

    fun recoverTopicsFromPinnedText(pinnedText: String?): VaultRecoveryManifest? {
        if (pinnedText.isNullOrBlank()) return null
        return TelegramPayloadBuilder.parseRecoveryManifestJson(pinnedText)
    }

    suspend fun completeSetupAndPinCard(
        botToken: String,
        botIdentity: BotIdentity,
        chatId: String,
        topicGroundFloorId: Long,
        topicMainFloorId: Long,
        protectContent: Boolean,
        stagingCapMb: Int
    ): Result<Long> = runCatching {
        TelegramPayloadBuilder.assertAllowedVideoTopic(topicGroundFloorId)
        TelegramPayloadBuilder.assertAllowedVideoTopic(topicMainFloorId)

        val nowSec = System.currentTimeMillis() / 1_000L
        val statusText = TelegramPayloadBuilder.buildStatusCardText(
            botUsername = botIdentity.username,
            isConnected = true,
            uploadedCount = 0,
            pendingCount = dao.countPendingBackupClips(),
            stagingUsedMb = stagingUsedBytes() / (1024f * 1024f),
            stagingCapMb = stagingCapMb,
            lastUploadedLabel = null,
            protectContent = protectContent,
            updatedEpochSec = nowSec
        )
        val manifest = VaultRecoveryManifest(
            chatId = chatId.trim(),
            topicGroundFloorId = topicGroundFloorId,
            topicMainFloorId = topicMainFloorId,
            protectContent = protectContent,
            updatedAtEpochSec = nowSec
        )
        val cardBody = "$statusText\n\nMiCamManifest:\n${TelegramPayloadBuilder.buildRecoveryManifestJson(manifest)}"
        val existingSavedPin = vaultStore.currentPrefs().telegramPinnedStatusMsgId
        val auditPin = runCatching {
            apiClient.auditGroup(botToken.trim(), chatId.trim(), botIdentity.id)
        }.getOrNull()?.let { audit ->
            if (audit.pinnedMessageId > 0L && audit.pinnedMessageText?.contains("MiCam") == true) {
                audit.pinnedMessageId
            } else 0L
        } ?: 0L
        val candidatePinId = when {
            existingSavedPin > 0L -> existingSavedPin
            auditPin > 0L -> auditPin
            else -> 0L
        }

        val editedExisting = if (candidatePinId > 0L) {
            runCatching {
                apiClient.editMessageText(botToken.trim(), chatId.trim(), candidatePinId, cardBody)
            }.getOrDefault(false)
        } else false

        val msgId = if (editedExisting) {
            candidatePinId
        } else {
            val newMsgId = apiClient.sendMessage(
                token = botToken.trim(),
                chatId = chatId.trim(),
                text = cardBody,
                threadId = null,
                disableNotification = true,
                protectContent = protectContent
            )
            runCatching { apiClient.pinChatMessage(botToken.trim(), chatId.trim(), newMsgId, disableNotification = true) }
            newMsgId
        }

        vaultStore.saveConnectedVault(
            botToken = botToken,
            botIdentity = botIdentity,
            chatId = chatId,
            topicGeneralId = TelegramPayloadBuilder.GENERAL_TOPIC_THREAD_ID,
            topicGroundFloorId = topicGroundFloorId,
            topicMainFloorId = topicMainFloorId,
            pinnedStatusMsgId = msgId,
            protectContent = protectContent,
            stagingCapMb = stagingCapMb
        )
        lastStatusCardEditMs = System.currentTimeMillis()
        refreshHealthSnapshot()
        ConnectionTraceLog.append(
            TraceTag.TG,
            TraceLevel.OK,
            "Vault connected @${botIdentity.username} chat=${TelegramRedactor.maskChatId(chatId)} pin=$msgId"
        )
        msgId
    }

    // ---- Backup Control ----

    fun startBackupNow() {
        pauseRequested = false
        cancelRequested = false
        val scheduled = TelegramUploadJobService.scheduleUidtBackup(context)
        if (!scheduled && foregroundBackupJob?.isActive != true) {
            foregroundBackupJob = scope.launch {
                runSingleLaneBackupPass { _, _ -> }
            }
        }
    }

    fun pauseBackup() {
        pauseRequested = true
        _activeBackup.update { it.copy(isPaused = true, stage = "Paused") }
        ConnectionTraceLog.append(TraceTag.TG, TraceLevel.INFO, "Backup paused by user/system")
    }

    fun resumeBackup() {
        pauseRequested = false
        cancelRequested = false
        _activeBackup.update { it.copy(isPaused = false, stage = "Resuming…") }
        startBackupNow()
    }

    fun cancelBackup() {
        cancelRequested = true
        pauseRequested = false
        TelegramUploadJobService.cancelUidtBackup(context)
        foregroundBackupJob?.cancel()
        scope.launch(Dispatchers.IO) { cleanOrphanedPartFiles() }
        _activeBackup.value = ActiveBackupProgress(stage = "Cancelled")
        ConnectionTraceLog.append(TraceTag.TG, TraceLevel.INFO, "Backup cancelled by user")
    }

    suspend fun runSingleLaneBackupPass(
        onProgress: (label: String, pct: Int) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        if (!uploadMutex.tryLock()) return@withContext false
        try {
            cleanOrphanedPartFiles()
            val prefs = vaultStore.currentPrefs()
            if (vaultStore.resolveVaultState(prefs) != VaultState.CONNECTED) {
                return@withContext false
            }
            val token = prefs.telegramBotToken
            val chatId = prefs.telegramChatId
            val minStartSec = minStartSecForWindow(prefs.telegramSyncWindow)
            val pending = if (minStartSec > 0L) {
                dao.getPendingBackupClipsSince(minStartSec = minStartSec, limit = 25)
            } else {
                dao.getPendingBackupClips(limit = 25)
            }
            if (pending.isEmpty()) {
                _activeBackup.value = ActiveBackupProgress(isActive = false, stage = "All caught up")
                refreshHealthSnapshot()
                return@withContext false
            }

            var completed = 0
            var pausedDueToCamera = false
            val backoffMs = longArrayOf(2_000L, 5_000L, 15_000L)

            for ((idx, clip) in pending.withIndex()) {
                if (pauseRequested || cancelRequested) break
                val threadId = topicIdForCamera(clip.cameraId, prefs)
                if (threadId <= TelegramPayloadBuilder.GENERAL_TOPIC_THREAD_ID) {
                    ConnectionTraceLog.append(
                        TraceTag.TG,
                        TraceLevel.WARN,
                        "Skipped ${clip.id}: missing dedicated camera topic (blocked Topic 1)"
                    )
                    continue
                }

                val remaining = pending.size - idx
                _activeBackup.value = ActiveBackupProgress(
                    isActive = true,
                    isPaused = false,
                    cameraName = clip.cameraName,
                    clipLabel = clip.timeLabel.ifBlank { clip.dateKey },
                    stage = "Staging via RDT 1…",
                    queueRemaining = remaining,
                    completedThisSession = completed
                )
                onProgress("Staging ${clip.cameraName}", -1)

                var staged: Triple<File, String, File?>? = null
                var isEmptyClip = false
                var isCapReached = false
                var cameraUnreachable = false

                for (attempt in 0..backoffMs.size) {
                    if (pauseRequested || cancelRequested) break
                    val hasLocal = clip.localPath?.let { File(it) }?.exists() == true
                    if (!hasLocal) {
                        val connected = protocolEngine.ensureConnected(clip.cameraId, startVideo = false)
                        if (!connected) {
                            cameraUnreachable = true
                            if (attempt < backoffMs.size) {
                                _activeBackup.update {
                                    it.copy(stage = "Reconnecting ${clip.cameraName} (retry ${attempt + 1}/${backoffMs.size})…")
                                }
                                delay(backoffMs[attempt])
                                continue
                            } else {
                                break
                            }
                        }
                    }

                    val outcome = stageClipToVaultOutcome(clip, prefs.telegramStagingCapMb)
                    when (outcome) {
                        is StageOutcome.Ready -> {
                            staged = outcome.triple
                            cameraUnreachable = false
                            break
                        }
                        StageOutcome.EmptyEntry -> {
                            isEmptyClip = true
                            break
                        }
                        StageOutcome.CapReached -> {
                            isCapReached = true
                            break
                        }
                        is StageOutcome.TransientError -> {
                            cameraUnreachable = true
                            if (attempt < backoffMs.size) {
                                ConnectionTraceLog.append(
                                    TraceTag.TG,
                                    TraceLevel.WARN,
                                    "RDT 1 staging failed (${outcome.reason}) — retrying same clip in ${backoffMs[attempt] / 1000}s (${attempt + 1}/${backoffMs.size})"
                                )
                                _activeBackup.update {
                                    it.copy(stage = "Camera busy — retrying in ${backoffMs[attempt] / 1000}s…")
                                }
                                delay(backoffMs[attempt])
                            }
                        }
                    }
                }

                if (pauseRequested || cancelRequested) break
                if (isCapReached) {
                    pausedDueToCamera = true
                    _activeBackup.update { it.copy(isPaused = true, stage = "Staging cap reached — paused") }
                    break
                }
                if (isEmptyClip) {
                    continue
                }
                if (staged == null) {
                    if (cameraUnreachable) {
                        pausedDueToCamera = true
                        ConnectionTraceLog.append(
                            TraceTag.TG,
                            TraceLevel.WARN,
                            "Camera unreachable after ${backoffMs.size} retries — pausing backup cleanly"
                        )
                        _activeBackup.update { it.copy(isPaused = true, stage = "Camera unreachable — paused") }
                        break
                    }
                    continue
                }

                val (mp4File, sha256Hex, thumbFile) = staged
                val sizeBytes = mp4File.length()

                if (!apiClient.rateLimiter.validateUploadSize(sizeBytes)) {
                    ConnectionTraceLog.append(
                        TraceTag.TG,
                        TraceLevel.WARN,
                        "Clip ${clip.id} (${sizeBytes / 1024}KB) exceeds 48 MB Bot API limit; skipping."
                    )
                    runCatching { mp4File.delete() }
                    runCatching { thumbFile?.delete() }
                    continue
                }

                _activeBackup.update {
                    it.copy(stage = "Uploading to Telegram…", totalBytes = sizeBytes)
                }
                onProgress("Uploading ${clip.cameraName}", 50)

                val caption = TelegramPayloadBuilder.formatVideoCaption(
                    cameraName = clip.cameraName,
                    startEpochSec = clip.rdtStartSec,
                    endEpochSec = clip.rdtStartSec + clip.durationSec.coerceAtLeast(1),
                    sizeBytes = sizeBytes,
                    sha256Hex = sha256Hex,
                    codecTag = clip.codecTag ?: "hevc"
                )
                val dims = probeVideoDimensions(mp4File)
                val startedMs = System.currentTimeMillis()
                try {
                    val msgId = apiClient.sendVideo(
                        token = token,
                        chatId = chatId,
                        threadId = threadId,
                        videoFile = mp4File,
                        caption = caption,
                        durationSec = clip.durationSec.coerceAtLeast(1),
                        width = dims.first,
                        height = dims.second,
                        protectContent = prefs.telegramProtectContent,
                        thumbFile = thumbFile
                    )
                    // Commit Room ledger FIRST, delete staged file ONLY after ok:true + valid message_id + DB commit
                    if (msgId > 0L) {
                        dao.updateClipTelegramUploaded(clip.id, msgId, chatId, threadId)
                        runCatching { mp4File.delete() }
                        runCatching { thumbFile?.delete() }
                        completed++
                        val elapsedSec = ((System.currentTimeMillis() - startedMs).coerceAtLeast(1L)) / 1000f
                        val speedMbps = (sizeBytes.toFloat() / (1024f * 1024f)) / elapsedSec
                        _activeBackup.update {
                            it.copy(
                                bytesTransferred = sizeBytes,
                                speedMbps = speedMbps,
                                completedThisSession = completed,
                                queueRemaining = (remaining - 1).coerceAtLeast(0),
                                stage = "Uploaded"
                            )
                        }
                        maybeUpdatePinnedStatusCard(
                            prefs = prefs,
                            lastLabel = TelegramPayloadBuilder.formatBackupLabel(
                                clip.cameraName,
                                clip.rdtStartSec,
                                clip.rdtStartSec + clip.durationSec.coerceAtLeast(1)
                            ),
                            force = false
                        )
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: TelegramApiException) {
                    if (e.isAuthError) {
                        vaultStore.markAuthError(e.safeDescription)
                        ConnectionTraceLog.append(TraceTag.TG, TraceLevel.ERROR, "AUTH_ERROR: ${e.safeDescription}")
                        break
                    }
                    if (!cancelRequested && !pauseRequested) {
                        ConnectionTraceLog.append(TraceTag.TG, TraceLevel.WARN, "Upload failed for ${clip.id}: ${e.safeDescription}")
                    }
                } catch (t: Throwable) {
                    if (!cancelRequested && !pauseRequested) {
                        ConnectionTraceLog.append(
                            TraceTag.TG,
                            TraceLevel.WARN,
                            "Upload error for ${clip.id}: ${TelegramRedactor.sanitize(t.message ?: t.javaClass.simpleName)}"
                        )
                    }
                }
            }

            cleanOrphanedPartFiles()
            val finalStage = when {
                pausedDueToCamera -> _activeBackup.value.stage.ifBlank { "Camera unreachable — paused" }
                pauseRequested -> "Paused"
                cancelRequested -> "Cancelled"
                else -> "All caught up"
            }
            _activeBackup.update {
                it.copy(
                    isActive = false,
                    isPaused = pausedDueToCamera || pauseRequested,
                    stage = finalStage,
                    completedThisSession = completed
                )
            }
            refreshHealthSnapshot()
            return@withContext false
        } finally {
            uploadMutex.unlock()
        }
    }

    /**
     * Low-allocation staging into `filesDir/vault_staging/<Camera>/<YYYY-MM-DD>/<ts>.mp4.part`
     * with `ByteArray(2048)` + `BufferedOutputStream` + on-the-fly SHA-256 verification and atomic rename.
     */
    private sealed class StageOutcome {
        data class Ready(val triple: Triple<File, String, File?>) : StageOutcome()
        data object EmptyEntry : StageOutcome()
        data object CapReached : StageOutcome()
        data class TransientError(val reason: String) : StageOutcome()
    }

    private suspend fun stageClipToVaultOutcome(
        clip: ClipLedgerEntity,
        capMb: Int
    ): StageOutcome = withContext(Dispatchers.IO) {
        val capBytes = capMb.coerceIn(128, 1024).toLong() * 1024L * 1024L
        if (stagingUsedBytes() >= capBytes) {
            ConnectionTraceLog.append(TraceTag.TG, TraceLevel.WARN, "Staging cap (${capMb}MB) reached; pause staging")
            return@withContext StageOutcome.CapReached
        }

        val camSlug = clip.cameraName.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { clip.cameraId }
        val dateStr = clip.dateKey.ifBlank {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("Asia/Kolkata") }
                .format(Date(clip.rdtStartSec * 1_000L))
        }
        val dir = File(stagingRoot, "$camSlug/$dateStr").apply { mkdirs() }
        val partFile = File(dir, "${clip.rdtStartSec}.mp4.part")
        val finalFile = File(dir, "${clip.rdtStartSec}.mp4")

        // If already staged at finalFile (or inside stagingRoot), hash directly in place (zero self-copy)
        val existingLocal = clip.localPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 1024L }
        if (existingLocal != null) {
            val stagingCanonical = runCatching { stagingRoot.canonicalPath }.getOrElse { stagingRoot.absolutePath }
            val existingCanonical = runCatching { existingLocal.canonicalPath }.getOrElse { existingLocal.absolutePath }
            val finalCanonical = runCatching { finalFile.canonicalPath }.getOrElse { finalFile.absolutePath }
            if (existingCanonical == finalCanonical || existingCanonical.startsWith("$stagingCanonical${File.separator}")) {
                val sha256Hex = computeSha256(existingLocal)
                return@withContext StageOutcome.Ready(Triple(existingLocal, sha256Hex, null))
            }
        }

        val sha256Hex: String = if (existingLocal != null) {
            copyWithSha256(existingLocal, partFile)
        } else {
            val res = protocolEngine.downloadRdt1Clip(clip.cameraId, clip.rdtStartSec, partFile)
            val dl = res.getOrNull() ?: run {
                runCatching { partFile.delete() }
                val err = res.exceptionOrNull()?.message ?: "RDT 1 failed"
                return@withContext StageOutcome.TransientError(err)
            }
            if (dl.isEmptyEntry || !partFile.exists() || partFile.length() < 1024L) {
                runCatching { partFile.delete() }
                return@withContext StageOutcome.EmptyEntry
            }
            computeSha256(partFile)
        }

        if (finalFile.exists()) finalFile.delete()
        if (!partFile.renameTo(finalFile)) {
            runCatching { partFile.delete() }
            return@withContext StageOutcome.TransientError("rename failed")
        }
        StageOutcome.Ready(Triple(finalFile, sha256Hex, null))
    }

    private fun cleanOrphanedPartFiles() {
        if (!stagingRoot.exists()) return
        runCatching {
            stagingRoot.walkTopDown()
                .filter { it.isFile && it.name.endsWith(".part") }
                .forEach { it.delete() }
        }
    }

    private fun minStartSecForWindow(window: com.example.core.data.datastore.SyncWindow): Long {
        if (window.lookbackSec <= 0L) return 0L
        return ((System.currentTimeMillis() / 1_000L) - window.lookbackSec).coerceAtLeast(0L)
    }

    private fun copyWithSha256(src: File, dst: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(2048)
        BufferedInputStream(FileInputStream(src)).use { input ->
            BufferedOutputStream(FileOutputStream(dst)).use { output ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                    output.write(buf, 0, read)
                }
                output.flush()
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(2048)
        BufferedInputStream(FileInputStream(file)).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun probeVideoDimensions(mp4: File): Pair<Int, Int> {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(mp4.absolutePath)
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 640
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 360
            w to h
        } catch (_: Throwable) {
            640 to 360
        } finally {
            runCatching { mmr.release() }
        }
    }

    // ---- Settings, Cache, Disconnect & Status Card ----

    suspend fun updateVaultSettings(
        protectContent: Boolean? = null,
        stagingCapMb: Int? = null,
        autoSyncTelegram: Boolean? = null,
        syncWindow: com.example.core.data.datastore.SyncWindow? = null
    ) {
        vaultStore.updateSettings(protectContent, stagingCapMb, autoSyncTelegram, syncWindow = syncWindow)
        refreshHealthSnapshot()
    }

    suspend fun clearStagingCache(): Float = withContext(Dispatchers.IO) {
        val before = stagingUsedBytes()
        stagingRoot.deleteRecursively()
        stagingRoot.mkdirs()
        refreshHealthSnapshot()
        before / (1024f * 1024f)
    }

    suspend fun logoutAndDisconnect(clearLocalBackupStatus: Boolean) = withContext(Dispatchers.IO) {
        cancelBackup()
        clearStagingCache()
        if (clearLocalBackupStatus) {
            dao.clearTelegramUploadStatus()
        }
        vaultStore.wipeBotTokenAndDisconnect()
        _smokeTestReport.value = null
        refreshHealthSnapshot()
        ConnectionTraceLog.append(
            TraceTag.TG,
            TraceLevel.INFO,
            "Bot disconnected (token wiped, clearLocalStatus=$clearLocalBackupStatus)"
        )
    }

    private suspend fun maybeUpdatePinnedStatusCard(
        prefs: MiCamPreferences,
        lastLabel: String?,
        force: Boolean
    ): Boolean {
        val msgId = prefs.telegramPinnedStatusMsgId
        if (msgId <= 0L) return false
        val now = System.currentTimeMillis()
        if (!force && now - lastStatusCardEditMs < STATUS_CARD_THROTTLE_MS) return false

        val text = TelegramPayloadBuilder.buildStatusCardText(
            botUsername = prefs.telegramBotUsername,
            isConnected = vaultStore.resolveVaultState(prefs) == VaultState.CONNECTED,
            uploadedCount = dao.countClips() - dao.countPendingBackupClips(),
            pendingCount = dao.countPendingBackupClips(),
            stagingUsedMb = stagingUsedBytes() / (1024f * 1024f),
            stagingCapMb = prefs.telegramStagingCapMb,
            lastUploadedLabel = lastLabel,
            protectContent = prefs.telegramProtectContent,
            updatedEpochSec = now / 1_000L
        )
        return runCatching {
            val ok = apiClient.editMessageText(prefs.telegramBotToken, prefs.telegramChatId, msgId, text)
            if (ok) lastStatusCardEditMs = now
            ok
        }.getOrDefault(false)
    }

    /**
     * Safe, read/pin-only smoke test invoked from Vault Dashboard AND Labs `M5.4`.
     */
    suspend fun runSmokeTest(): TelegramSmokeTestReport = withContext(Dispatchers.IO) {
        val prefs = vaultStore.currentPrefs()
        if (vaultStore.resolveVaultState(prefs) == VaultState.NOT_CONFIGURED) {
            return@withContext TelegramSmokeTestReport(
                passed = false,
                summary = "Vault not configured",
                details = listOf("Complete the 4-step Telegram Vault setup wizard first.")
            ).also { _smokeTestReport.value = it }
        }
        val details = mutableListOf<String>()
        var getMeMs = 0L
        var auditPassed = false
        var pingOk = false
        var statusUpdated = false

        try {
            val (me, ms) = apiClient.getMe(prefs.telegramBotToken)
            getMeMs = ms
            pingOk = true
            details.add("getMe OK (@${me.username}, ${ms}ms)")
            vaultStore.clearAuthError()

            val audit = apiClient.auditGroup(prefs.telegramBotToken, prefs.telegramChatId, me.id)
            auditPassed = audit.passed
            if (audit.passed) {
                details.add("Security audit PASS (${TelegramRedactor.maskChatId(prefs.telegramChatId)})")
            } else {
                details.add("Security audit FAIL: ${audit.failures.joinToString("; ")}")
            }

            if (prefs.telegramPinnedStatusMsgId > 0L) {
                statusUpdated = maybeUpdatePinnedStatusCard(prefs, lastLabel = "Smoke test OK", force = true)
                details.add(if (statusUpdated) "Pinned status card updated" else "Pinned status card edit skipped/failed")
            } else {
                details.add("No pinned status card ID saved")
            }
        } catch (e: TelegramApiException) {
            if (e.isAuthError) {
                vaultStore.markAuthError(e.safeDescription)
            }
            details.add("API error: ${e.safeDescription}")
        } catch (t: Throwable) {
            details.add("Error: ${TelegramRedactor.sanitize(t.message ?: t.javaClass.simpleName)}")
        }

        val allOk = pingOk && auditPassed
        val report = TelegramSmokeTestReport(
            passed = allOk,
            summary = if (allOk) "PASS • ${getMeMs}ms • Private supergroup OK" else "FAIL • ${details.lastOrNull().orEmpty()}",
            getMeLatencyMs = getMeMs,
            auditPassed = auditPassed,
            pingOk = pingOk,
            statusCardUpdated = statusUpdated,
            details = details
        )
        _smokeTestReport.value = report
        refreshHealthSnapshot()
        ConnectionTraceLog.append(
            TraceTag.TG,
            if (allOk) TraceLevel.OK else TraceLevel.WARN,
            "Smoke test: ${report.summary}"
        )
        report
    }

    suspend fun refreshHealthSnapshot() = withContext(Dispatchers.IO) {
        val prefs = vaultStore.currentPrefs()
        val state = vaultStore.resolveVaultState(prefs)
        val minStartSec = minStartSecForWindow(prefs.telegramSyncWindow)
        val queueCount = runCatching {
            if (minStartSec > 0L) dao.countPendingBackupClipsSince(minStartSec) else dao.countPendingBackupClips()
        }.getOrDefault(0)
        _health.value = TelegramHealthSnapshot(
            vaultState = state,
            botUsername = prefs.telegramBotUsername,
            botDisplayName = prefs.telegramBotDisplayName,
            maskedChatId = if (prefs.telegramChatId.isNotBlank()) TelegramRedactor.maskChatId(prefs.telegramChatId) else "",
            lastPingMs = apiClient.lastPingMs,
            lastResponseCode = apiClient.lastHttpCode,
            lastOkEpochMs = apiClient.lastOkEpochMs,
            lastError = prefs.telegramLastAuthError.ifBlank { apiClient.lastErrorSafe },
            requestsSent = apiClient.requestsSent,
            responsesReceived = apiClient.responsesReceived,
            msgsInLastMinute = apiClient.rateLimiter.msgsInLastMinute(),
            queueCount = queueCount,
            stagingUsedMb = stagingUsedBytes() / (1024f * 1024f),
            stagingCapMb = prefs.telegramStagingCapMb,
            protectContent = prefs.telegramProtectContent,
            topicGeneralId = prefs.topicGeneralId,
            topicGroundFloorId = prefs.topicGroundFloorId,
            topicMainFloorId = prefs.topicMainFloorId,
            pinnedStatusMsgId = prefs.telegramPinnedStatusMsgId,
            lastBackupLabel = recentActivity.value.firstOrNull()?.label ?: "No backups yet"
        )
    }

    fun buildMetricsJsonForReport(): String {
        val h = _health.value
        val s = _smokeTestReport.value
        return buildString {
            append("{")
            append("\"state\":\"${h.vaultState.name}\",")
            append("\"chat\":\"${TelegramRedactor.maskChatId(h.maskedChatId)}\",")
            append("\"pingMs\":${h.lastPingMs},")
            append("\"httpCode\":${h.lastResponseCode},")
            append("\"sent\":${h.requestsSent},")
            append("\"recv\":${h.responsesReceived},")
            append("\"msgsLastMin\":${h.msgsInLastMinute},")
            append("\"queue\":${h.queueCount},")
            append("\"protectContent\":${h.protectContent},")
            append("\"stagingMb\":${"%.1f".format(Locale.US, h.stagingUsedMb)},")
            append("\"smokePassed\":${s?.passed ?: false}")
            append("}")
        }
    }

    private fun stagingUsedBytes(): Long {
        if (!stagingRoot.exists()) return 0L
        return stagingRoot.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    private fun topicIdForCamera(cameraId: String, prefs: MiCamPreferences): Long = when (cameraId) {
        "groundfloor" -> prefs.topicGroundFloorId
        "mainfloor" -> prefs.topicMainFloorId
        else -> TelegramPayloadBuilder.GENERAL_TOPIC_THREAD_ID
    }

    companion object {
        private const val STATUS_CARD_THROTTLE_MS = 30_000L
        const val ICON_COLOR_BLUE = 0x6FB9F0
        const val ICON_COLOR_GREEN = 0x8EEE98
    }
}
