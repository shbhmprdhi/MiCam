package com.example.core.data

import com.example.core.data.datastore.MiCamPreferences
import com.example.core.data.db.ClipLedgerEntity
import com.example.core.data.db.MiCamDao
import com.example.core.data.db.MissingGapEntity
import com.example.core.protocol.CameraDeviceState
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.RdtProtocol
import com.example.core.protocol.RealXiaomiProtocolEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Orchestrates Milestone 3 RDT gallery workflows:
 * - RDT 6 timeline sync + `>90s` power-cut gap detection (preserving local/Telegram columns on upsert)
 * - Unthrottled lazy RDT 5 thumbnail loading with disk cache + local MP4 `MediaMetadataRetriever` fallback
 * - Streaming RDT 1 MP4 downloads -> length/SHA-256 readback -> ISO BMFF audit -> atomic promotion
 * - Multi-select actions (`Save to Phone`, `Queue for Telegram`, `Clear Local Cache`)
 * - 4 dedicated Labs verification tests with `[USER]`/`[VERIFY]` trace logging
 */
class RdtGalleryController(
    private val dao: MiCamDao,
    private val realEngine: RealXiaomiProtocolEngine,
    private val galleryManager: RdtGalleryManager,
    private val preferencesFlow: kotlinx.coroutines.flow.Flow<MiCamPreferences>
) {
    private val _downloadStates = MutableStateFlow<Map<String, ClipDownloadState>>(emptyMap())
    val downloadStates: StateFlow<Map<String, ClipDownloadState>> = _downloadStates.asStateFlow()

    private val _thumbnailPaths = MutableStateFlow<Map<String, String>>(emptyMap())
    val thumbnailPaths: StateFlow<Map<String, String>> = _thumbnailPaths.asStateFlow()

    private val _stagingUsedMb = MutableStateFlow(0f)
    val stagingUsedMb: StateFlow<Float> = _stagingUsedMb.asStateFlow()

    private val _labsTestReports = MutableStateFlow<Map<RdtLabTestKind, RdtLabTestReport>>(emptyMap())
    val labsTestReports: StateFlow<Map<RdtLabTestKind, RdtLabTestReport>> = _labsTestReports.asStateFlow()

    private val inFlightThumbs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun refreshStagingUsage() {
        _stagingUsedMb.value = galleryManager.stagingUsedBytes() / (1024f * 1024f)
    }

    suspend fun syncRdt6Timeline(
        cameraId: String,
        cameras: List<CameraDeviceState>
    ): Result<Int> = withContext(Dispatchers.IO) {
        com.example.core.data.BootGate.auditRdtCall()
        val cam = cameras.firstOrNull { it.id == cameraId }
        val camName = cam?.displayName ?: cameraId
        val camDid = cam?.did.orEmpty()
        ConnectionTraceLog.userAction(camName, "Sync RDT 6 microSD timeline")

        val res = realEngine.fetchRdt6Timeline(cameraId)
        val records = res.getOrElse { return@withContext Result.failure(it) }

        val prefs = preferencesFlow.first()
        val existingByKey = dao.getClipsForCamera(cameraId)
            .associateBy { it.rdtStartSec }

        val topicThreadId = when (cameraId) {
            "groundfloor" -> prefs.topicGroundFloorId
            "mainfloor" -> prefs.topicMainFloorId
            else -> prefs.topicGeneralId
        }

        val newRows = ArrayList<ClipLedgerEntity>()
        val changedRows = ArrayList<ClipLedgerEntity>()
        for (rec in records) {
            val existing = existingByKey[rec.startSec]
            val dateKey = RdtProtocol.formatIstDate(rec.startSec)
            val hour = RdtProtocol.formatIstHour(rec.startSec)
            val startLabel = RdtProtocol.formatIstHourMinute(rec.startSec)
            val endLabel = RdtProtocol.formatIstHourMinute(rec.startSec + 60L)
            val timeLabel = "$startLabel–$endLabel"
            val startedAtMs = rec.startSec * 1000L
            val resolvedDid = camDid.ifBlank { existing?.cameraDid.orEmpty() }
            if (existing == null) {
                newRows.add(
                    ClipLedgerEntity(
                        id = "${cameraId}_${rec.startSec}",
                        cameraId = cameraId,
                        cameraName = camName,
                        eventType = "Continuous",
                        startedAtMs = startedAtMs,
                        durationSec = 60,
                        sizeMb = 0f,
                        timeLabel = timeLabel,
                        faststartVerified = false,
                        uploadStatus = "SD_ONLY",
                        telegramMessageId = null,
                        cameraDid = resolvedDid,
                        rdtStartSec = rec.startSec,
                        dateKey = dateKey,
                        hourOfDay = hour,
                        opaqueFlags = rec.opaque,
                        localPath = null,
                        sha256 = null,
                        codecTag = null,
                        telegramChatId = prefs.telegramChatId.takeIf { it.isNotBlank() && it != "-100" },
                        telegramThreadId = topicThreadId
                    )
                )
            } else if (
                existing.cameraName != camName ||
                existing.startedAtMs != startedAtMs ||
                existing.timeLabel != timeLabel ||
                existing.cameraDid != resolvedDid ||
                existing.dateKey != dateKey ||
                existing.hourOfDay != hour ||
                existing.opaqueFlags != rec.opaque
            ) {
                changedRows.add(
                    existing.copy(
                        cameraName = camName,
                        startedAtMs = startedAtMs,
                        timeLabel = timeLabel,
                        cameraDid = resolvedDid,
                        dateKey = dateKey,
                        hourOfDay = hour,
                        opaqueFlags = rec.opaque
                    )
                )
            }
        }

        // Batch-insert only new clips and update only clips whose metadata changed (preserves upload/local state).
        newRows.chunked(250).forEach { chunk -> dao.insertClipsIgnore(chunk) }
        changedRows.chunked(250).forEach { chunk -> dao.updateClipsTimelineMetadataBatch(chunk) }

        // Detect power-cut / MISSING spans (>90s)
        val detectedGaps = RdtProtocol.detectMissingGaps(records)
        dao.deleteGapsForCamera(cameraId)
        if (detectedGaps.isNotEmpty()) {
            val gapEntities = detectedGaps.map { gap ->
                MissingGapEntity(
                    id = "gap_${cameraId}_${gap.prevStartSec}_${gap.nextStartSec}",
                    cameraId = cameraId,
                    gapStartMs = gap.prevStartSec * 1000L,
                    gapEndMs = gap.nextStartSec * 1000L,
                    reason = "Power cut / Missing (${RdtProtocol.formatGapDurationShort(gap.gapDurationSec)})",
                    resolved = false,
                    cameraDid = camDid,
                    dateKey = gap.dateKey
                )
            }
            gapEntities.chunked(200).forEach { chunk -> dao.upsertGaps(chunk) }
        }
        refreshStagingUsage()
        Result.success(records.size)
    }

    suspend fun loadThumbnailIfNeeded(clip: ClipLedgerEntity): File? = withContext(Dispatchers.IO) {
        if (clip.rdtStartSec <= 0L) return@withContext null
        val key = "${clip.cameraId}_${clip.rdtStartSec}"
        val didKey = clip.cameraDid.ifBlank { clip.cameraId }
        val cachedFile = galleryManager.thumbnailFile(didKey, clip.rdtStartSec)
        if (cachedFile.exists() && cachedFile.length() > 16L) {
            _thumbnailPaths.update { if (it[key] == cachedFile.absolutePath) it else it + (key to cachedFile.absolutePath) }
            return@withContext cachedFile
        }
        if (!inFlightThumbs.add(key)) return@withContext null
        try {
            val prefs = preferencesFlow.first()
            var resultFile: File? = null
            if (prefs.rdt5ThumbEnabled) {
                val res = realEngine.fetchRdt5Thumbnail(clip.cameraId, clip.rdtStartSec, verboseTrace = false)
                res.onSuccess { binary ->
                    if (binary is RdtProtocol.RdtBinaryResult.Data) {
                        resultFile = galleryManager.saveVerifiedThumbnail(didKey, clip.rdtStartSec, binary.bytes)
                    }
                }
            }
            // Fallback: extract frame from locally staged MP4 if RDT 5 returned empty or disabled
            if (resultFile == null && !clip.localPath.isNullOrBlank()) {
                val localMp4 = File(clip.localPath)
                if (localMp4.exists() && localMp4.length() > 0L) {
                    resultFile = galleryManager.extractThumbnailFromLocalMp4(localMp4, didKey, clip.rdtStartSec)
                }
            }
            if (resultFile != null) {
                _thumbnailPaths.update { it + (key to resultFile!!.absolutePath) }
            }
            resultFile
        } finally {
            inFlightThumbs.remove(key)
        }
    }

    suspend fun downloadClipRdt1(clip: ClipLedgerEntity): Result<File> = withContext(Dispatchers.IO) {
        if (clip.rdtStartSec <= 0L) {
            return@withContext Result.failure(IllegalArgumentException("Clip lacks RDT timestamp"))
        }
        val existingLocal = clip.localPath?.let { File(it) }
        if (existingLocal != null && existingLocal.exists() && existingLocal.length() > 0L) {
            return@withContext Result.success(existingLocal)
        }

        val dateKey = clip.dateKey.ifBlank { RdtProtocol.formatIstDate(clip.rdtStartSec) }
        val finalFile = galleryManager.stagedClipFile(clip.cameraName, dateKey, clip.rdtStartSec)
        val partFile = galleryManager.stagedPartFile(clip.cameraName, dateKey, clip.rdtStartSec)

        _downloadStates.update {
            it + (clip.id to ClipDownloadState(clip.id, 0L, 0L, inProgress = true))
        }
        ConnectionTraceLog.userAction(clip.cameraName, "Pull RDT 1 clip ${clip.timeLabel} (${clip.rdtStartSec})")

        val dlRes = realEngine.downloadRdt1Clip(
            cameraId = clip.cameraId,
            rdtStartSec = clip.rdtStartSec,
            destPartFile = partFile
        ) { written, total ->
            _downloadStates.update {
                it + (clip.id to ClipDownloadState(clip.id, written, total, inProgress = true))
            }
        }

        val dl = dlRes.getOrElse { err ->
            _downloadStates.update {
                it + (clip.id to ClipDownloadState(clip.id, 0L, 0L, inProgress = false, error = err.message))
            }
            return@withContext Result.failure(err)
        }

        if (dl.isEmptyEntry || dl.bytesWritten <= 0L) {
            val msg = "Camera returned empty MP4 for ${clip.timeLabel}"
            _downloadStates.update {
                it + (clip.id to ClipDownloadState(clip.id, 0L, 0L, inProgress = false, error = msg))
            }
            return@withContext Result.failure(IllegalStateException(msg))
        }

        val auditRes = galleryManager.verifyAndPromoteClip(
            partFile = partFile,
            finalFile = finalFile,
            expectedBytes = dl.bytesWritten,
            expectedSha256Hex = dl.sha256Hex
        )
        val audit = auditRes.getOrElse { err ->
            _downloadStates.update {
                it + (clip.id to ClipDownloadState(clip.id, 0L, 0L, inProgress = false, error = err.message))
            }
            return@withContext Result.failure(err)
        }

        val sizeMb = finalFile.length() / (1024f * 1024f)
        dao.updateClipLocalState(
            id = clip.id,
            localPath = finalFile.absolutePath,
            sha256 = dl.sha256Hex,
            sizeMb = sizeMb,
            codecTag = audit.codecTag,
            faststartVerified = audit.isFaststart
        )

        // Generate local thumbnail fallback if missing
        val didKey = clip.cameraDid.ifBlank { clip.cameraId }
        val thumbFile = galleryManager.thumbnailFile(didKey, clip.rdtStartSec)
        if (!thumbFile.exists()) {
            galleryManager.extractThumbnailFromLocalMp4(finalFile, didKey, clip.rdtStartSec)?.let { saved ->
                val tKey = "${clip.cameraId}_${clip.rdtStartSec}"
                _thumbnailPaths.update { it + (tKey to saved.absolutePath) }
            }
        }

        // Enforce configured staging cap softly (never evicts the clip we just downloaded)
        val prefs = preferencesFlow.first()
        galleryManager.clearLocalCache(capMb = prefs.stagingCapMb)
        refreshStagingUsage()

        _downloadStates.update { it - clip.id }
        Result.success(finalFile)
    }

    suspend fun saveClipsToPhone(clips: List<ClipLedgerEntity>): Result<Int> = withContext(Dispatchers.IO) {
        var savedCount = 0
        for (clip in clips) {
            val path = clip.localPath ?: continue
            val file = File(path)
            if (!file.exists()) continue
            val title = "MiCam_${clip.cameraName}_${clip.dateKey}_${clip.rdtStartSec}"
            val res = galleryManager.saveClipToPhoneMediaStore(file, clip.cameraName, title)
            if (res.isSuccess) savedCount++
        }
        if (savedCount > 0) {
            ConnectionTraceLog.verifyOk("Gallery", "Save to Phone", "exported $savedCount clip(s) to Downloads/MiCam Archives", 1L)
            Result.success(savedCount)
        } else {
            Result.failure(IllegalStateException("No locally downloaded clips in selection. Download first."))
        }
    }

    suspend fun queueClipsForTelegram(clips: List<ClipLedgerEntity>): Int = withContext(Dispatchers.IO) {
        val ids = clips.map { it.id }
        if (ids.isEmpty()) return@withContext 0
        dao.markClipsQueuedForTelegram(ids)
        ConnectionTraceLog.userAction("Gallery", "Queued ${ids.size} clip(s) for Telegram backup")
        ids.size
    }

    suspend fun clearLocalCacheForClips(clips: List<ClipLedgerEntity>): Float = withContext(Dispatchers.IO) {
        val paths = clips.mapNotNull { it.localPath }
        val freed = galleryManager.deleteClipFiles(paths)
        if (clips.isNotEmpty()) {
            dao.clearLocalPathsForClips(clips.map { it.id })
        }
        refreshStagingUsage()
        ConnectionTraceLog.userAction("Gallery", "Cleared ${"%.1f".format(Locale.US, freed / (1024f * 1024f))} MB local cache (${clips.size} clips)")
        freed / (1024f * 1024f)
    }

    suspend fun clearAllLocalCache(): Float = withContext(Dispatchers.IO) {
        val freed = galleryManager.clearLocalCache(capMb = null)
        dao.clearAllLocalPaths()
        refreshStagingUsage()
        freed / (1024f * 1024f)
    }

    suspend fun saveSnapshotFromClip(clip: ClipLedgerEntity, positionMs: Long): Result<String> {
        val path = clip.localPath ?: return Result.failure(IllegalStateException("Clip is not downloaded locally yet"))
        val res = galleryManager.saveSnapshotFromClip(File(path), positionMs, clip.cameraName, clip.rdtStartSec)
        res.onSuccess {
            ConnectionTraceLog.verifyOk(clip.cameraName, "Timeline snapshot", "saved at ${positionMs / 1000L}s", 1L)
        }
        return res
    }

    // ---- 4 Milestone 3 Labs Verification Tests ----

    suspend fun runRdt6AuditTest(cameraId: String, cameras: List<CameraDeviceState>): RdtLabTestReport {
        val start = System.currentTimeMillis()
        val syncRes = syncRdt6Timeline(cameraId, cameras)
        val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
        val report = syncRes.fold(
            onSuccess = { count ->
                val records = dao.getClipsForCamera(cameraId)
                val gaps = RdtProtocol.detectMissingGaps(
                    records.map { RdtProtocol.RdtTimelineRecord(it.rdtStartSec, it.opaqueFlags) }
                )
                val range = if (records.isNotEmpty()) {
                    "${RdtProtocol.formatIstDate(records.first().rdtStartSec)}..${RdtProtocol.formatIstDate(records.last().rdtStartSec)}"
                } else "none"
                RdtLabTestReport(
                    kind = RdtLabTestKind.RDT6_AUDIT,
                    passed = true,
                    summary = "PASS • $count entries • ${gaps.size} gaps",
                    detail = "Range: $range • ${elapsed}ms",
                    elapsedMs = elapsed
                )
            },
            onFailure = { err ->
                RdtLabTestReport(
                    kind = RdtLabTestKind.RDT6_AUDIT,
                    passed = false,
                    summary = "FAIL • ${err.message?.take(42)}",
                    detail = err.message ?: "RDT 6 failed",
                    elapsedMs = elapsed
                )
            }
        )
        _labsTestReports.update { it + (report.kind to report) }
        return report
    }

    suspend fun runRdt5PullTest(cameraId: String, cameras: List<CameraDeviceState>): RdtLabTestReport {
        val start = System.currentTimeMillis()
        val camName = cameras.firstOrNull { it.id == cameraId }?.displayName ?: cameraId
        ConnectionTraceLog.userAction(camName, "Labs: Test RDT 5 Thumbnail Pull")
        var clips = dao.getClipsForCamera(cameraId)
        if (clips.isEmpty()) {
            syncRdt6Timeline(cameraId, cameras)
            clips = dao.getClipsForCamera(cameraId)
        }
        val latest = clips.lastOrNull()
        val oldest = clips.firstOrNull()
        if (latest == null) {
            val report = RdtLabTestReport(
                kind = RdtLabTestKind.RDT5_THUMB,
                passed = false,
                summary = "FAIL • No RDT 6 records available",
                detail = "Run RDT 6 Audit first or check camera connection",
                elapsedMs = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            )
            _labsTestReports.update { it + (report.kind to report) }
            return report
        }

        val latestRes = realEngine.fetchRdt5Thumbnail(cameraId, latest.rdtStartSec, verboseTrace = true)
        val oldestRes = if (oldest != null && oldest.rdtStartSec != latest.rdtStartSec) {
            realEngine.fetchRdt5Thumbnail(cameraId, oldest.rdtStartSec, verboseTrace = true)
        } else null
        val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)

        val latestOk = latestRes.getOrNull()?.let { bin ->
            when (bin) {
                is RdtProtocol.RdtBinaryResult.Data -> RdtProtocol.isValidJpeg(bin.bytes)
                is RdtProtocol.RdtBinaryResult.EmptyEntry -> false
            }
        } ?: false
        val oldestHandled = oldestRes == null || oldestRes.isSuccess

        val latestDesc = when (val b = latestRes.getOrNull()) {
            is RdtProtocol.RdtBinaryResult.Data -> "${"%.1f".format(Locale.US, b.bytes.size / 1024f)}KB JPEG"
            is RdtProtocol.RdtBinaryResult.EmptyEntry -> "empty(status=${b.status})"
            null -> latestRes.exceptionOrNull()?.message ?: "err"
        }
        val oldestDesc = when (val b = oldestRes?.getOrNull()) {
            is RdtProtocol.RdtBinaryResult.Data -> "${"%.1f".format(Locale.US, b.bytes.size / 1024f)}KB JPEG"
            is RdtProtocol.RdtBinaryResult.EmptyEntry -> "empty ok"
            null -> if (oldestRes == null) "n/a" else "err"
        }

        val report = RdtLabTestReport(
            kind = RdtLabTestKind.RDT5_THUMB,
            passed = latestOk && oldestHandled,
            summary = if (latestOk && oldestHandled) "PASS • $latestDesc" else "FAIL • $latestDesc",
            detail = "Newest: $latestDesc • Oldest: $oldestDesc • ${elapsed}ms",
            elapsedMs = elapsed
        )
        _labsTestReports.update { it + (report.kind to report) }
        return report
    }

    suspend fun runRdt1PullAndAuditTest(cameraId: String, cameras: List<CameraDeviceState>): RdtLabTestReport {
        val start = System.currentTimeMillis()
        val camName = cameras.firstOrNull { it.id == cameraId }?.displayName ?: cameraId
        ConnectionTraceLog.userAction(camName, "Labs: Test RDT 1 MP4 Pull & ISO BMFF Audit")
        var clips = dao.getClipsForCamera(cameraId)
        if (clips.isEmpty()) {
            syncRdt6Timeline(cameraId, cameras)
            clips = dao.getClipsForCamera(cameraId)
        }
        val target = clips.lastOrNull()
        if (target == null) {
            val report = RdtLabTestReport(
                kind = RdtLabTestKind.RDT1_CLIP,
                passed = false,
                summary = "FAIL • No RDT 6 records available",
                detail = "Run RDT 6 Audit first",
                elapsedMs = 1L
            )
            _labsTestReports.update { it + (report.kind to report) }
            return report
        }

        val fileRes = downloadClipRdt1(target)
        val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
        val report = fileRes.fold(
            onSuccess = { mp4 ->
                val audit = RdtProtocol.inspectMp4File(mp4)
                val mb = mp4.length() / (1024f * 1024f)
                val fastLabel = if (audit.isFaststart) "faststart" else "moov-after-mdat"
                val detail = "${"%.2f".format(Locale.US, mb)}MB • ${audit.codecTag} • $fastLabel • boxes=${audit.boxOrder.joinToString(",")}"
                ConnectionTraceLog.verifyOk(camName, "RDT 1 ISO BMFF Audit", detail, elapsed)
                RdtLabTestReport(
                    kind = RdtLabTestKind.RDT1_CLIP,
                    passed = audit.isValidMp4,
                    summary = if (audit.isValidMp4) "PASS • ${audit.codecTag} • $fastLabel" else "FAIL • invalid MP4",
                    detail = detail,
                    elapsedMs = elapsed
                )
            },
            onFailure = { err ->
                RdtLabTestReport(
                    kind = RdtLabTestKind.RDT1_CLIP,
                    passed = false,
                    summary = "FAIL • ${err.message?.take(38)}",
                    detail = err.message ?: "RDT 1 failed",
                    elapsedMs = elapsed
                )
            }
        )
        _labsTestReports.update { it + (report.kind to report) }
        return report
    }

    suspend fun run2KSurfaceReplayTest(cameraId: String): RdtLabTestReport {
        val start = System.currentTimeMillis()
        val res = realEngine.verify2KSurfaceReplay(cameraId)
        val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
        val report = res.fold(
            onSuccess = { detail ->
                RdtLabTestReport(
                    kind = RdtLabTestKind.SURFACE_REPLAY_2K,
                    passed = true,
                    summary = "PASS • 2K rendered in ${elapsed}ms",
                    detail = detail,
                    elapsedMs = elapsed
                )
            },
            onFailure = { err ->
                RdtLabTestReport(
                    kind = RdtLabTestKind.SURFACE_REPLAY_2K,
                    passed = false,
                    summary = "FAIL • ${err.message?.take(38)}",
                    detail = err.message ?: "Surface replay timeout",
                    elapsedMs = elapsed
                )
            }
        )
        _labsTestReports.update { it + (report.kind to report) }
        return report
    }
}
