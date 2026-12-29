package com.example.core.rdt

import com.example.core.data.ClipDownloadState
import com.example.core.data.RdtGalleryController
import com.example.core.data.RdtLabTestKind
import com.example.core.data.RdtLabTestReport
import com.example.core.data.db.ClipLedgerEntity
import com.example.core.protocol.CameraDeviceState
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Self-contained microSD retrieval facade (`core.rdt`) wrapping RDT 6 timeline sync,
 * RDT 5 thumbnails, and RDT 1 MP4 streaming + gap detection for Timeline (and future Backup).
 */
class RdtRetrievalEngine(
    private val galleryControllerProvider: () -> RdtGalleryController
) {
    private val controller: RdtGalleryController
        get() = galleryControllerProvider()

    val downloadStates: StateFlow<Map<String, ClipDownloadState>>
        get() = controller.downloadStates

    val thumbnailPaths: StateFlow<Map<String, String>>
        get() = controller.thumbnailPaths

    val stagingUsedMb: StateFlow<Float>
        get() = controller.stagingUsedMb

    val labsTestReports: StateFlow<Map<RdtLabTestKind, RdtLabTestReport>>
        get() = controller.labsTestReports

    suspend fun syncTimeline(cameraId: String, cameras: List<CameraDeviceState>): Result<Int> =
        controller.syncRdt6Timeline(cameraId, cameras)

    suspend fun loadThumbnailIfNeeded(clip: ClipLedgerEntity) =
        controller.loadThumbnailIfNeeded(clip)

    suspend fun downloadClip(clip: ClipLedgerEntity): Result<File> =
        controller.downloadClipRdt1(clip)

    suspend fun saveClipsToDownloads(clips: List<ClipLedgerEntity>): Result<Int> =
        controller.saveClipsToPhone(clips)

    suspend fun saveSnapshotFromClip(clip: ClipLedgerEntity, positionMs: Long): Result<String> =
        controller.saveSnapshotFromClip(clip, positionMs)

    suspend fun clearCacheForClips(clips: List<ClipLedgerEntity>): Float =
        controller.clearLocalCacheForClips(clips)

    suspend fun clearAllCache(): Float =
        controller.clearAllLocalCache()

    suspend fun refreshStagingUsage() =
        controller.refreshStagingUsage()
}
