package com.example.core.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface MiCamDao {
    @Query("SELECT * FROM cameras ORDER BY id ASC")
    fun observeCameras(): Flow<List<CameraEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCameras(cameras: List<CameraEntity>)

    @Query("SELECT * FROM topics ORDER BY threadId ASC")
    fun observeTopics(): Flow<List<TopicEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTopics(topics: List<TopicEntity>)

    @Query("SELECT * FROM clip_ledger ORDER BY startedAtMs DESC")
    fun observeClipLedger(): Flow<List<ClipLedgerEntity>>

    @Query("SELECT * FROM clip_ledger WHERE cameraId = :cameraId ORDER BY rdtStartSec ASC, startedAtMs ASC")
    suspend fun getClipsForCamera(cameraId: String): List<ClipLedgerEntity>

    @Query("SELECT * FROM clip_ledger WHERE cameraId = :cameraId AND dateKey = :dateKey ORDER BY rdtStartSec ASC, startedAtMs ASC")
    suspend fun getClipsForCameraAndDate(cameraId: String, dateKey: String): List<ClipLedgerEntity>

    @Query("SELECT * FROM clip_ledger WHERE cameraId = :cameraId AND rdtStartSec = :rdtStartSec LIMIT 1")
    suspend fun getClipByKey(cameraId: String, rdtStartSec: Long): ClipLedgerEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertClips(clips: List<ClipLedgerEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertClipsIgnore(clips: List<ClipLedgerEntity>)

    @Query(
        """
        UPDATE clip_ledger
        SET cameraName = :cameraName,
            startedAtMs = :startedAtMs,
            timeLabel = :timeLabel,
            cameraDid = :cameraDid,
            dateKey = :dateKey,
            hourOfDay = :hourOfDay,
            opaqueFlags = :opaqueFlags
        WHERE cameraId = :cameraId AND rdtStartSec = :rdtStartSec
        """
    )
    suspend fun updateClipTimelineMetadata(
        cameraId: String,
        rdtStartSec: Long,
        cameraName: String,
        startedAtMs: Long,
        timeLabel: String,
        cameraDid: String,
        dateKey: String,
        hourOfDay: Int,
        opaqueFlags: Int
    )

    @Transaction
    suspend fun updateClipsTimelineMetadataBatch(clips: List<ClipLedgerEntity>) {
        if (clips.isEmpty()) return
        for (clip in clips) {
            updateClipTimelineMetadata(
                cameraId = clip.cameraId,
                rdtStartSec = clip.rdtStartSec,
                cameraName = clip.cameraName,
                startedAtMs = clip.startedAtMs,
                timeLabel = clip.timeLabel,
                cameraDid = clip.cameraDid,
                dateKey = clip.dateKey,
                hourOfDay = clip.hourOfDay,
                opaqueFlags = clip.opaqueFlags
            )
        }
    }

    @Transaction
    suspend fun upsertTimelineClipsPreservingUploadState(clips: List<ClipLedgerEntity>) {
        if (clips.isEmpty()) return
        insertClipsIgnore(clips)
        updateClipsTimelineMetadataBatch(clips)
    }

    @Query("UPDATE clip_ledger SET localPath = :localPath, sha256 = :sha256, sizeMb = :sizeMb, codecTag = :codecTag, faststartVerified = :faststartVerified WHERE id = :id")
    suspend fun updateClipLocalState(
        id: String,
        localPath: String?,
        sha256: String?,
        sizeMb: Float,
        codecTag: String?,
        faststartVerified: Boolean
    )

    @Query("UPDATE clip_ledger SET uploadStatus = 'QUEUED' WHERE id IN (:ids)")
    suspend fun markClipsQueuedForTelegram(ids: List<String>)

    @Query("UPDATE clip_ledger SET localPath = NULL, sha256 = NULL WHERE id IN (:ids)")
    suspend fun clearLocalPathsForClips(ids: List<String>)

    @Query("UPDATE clip_ledger SET localPath = NULL, sha256 = NULL WHERE localPath IS NOT NULL")
    suspend fun clearAllLocalPaths()

    @Query("SELECT COUNT(*) FROM clip_ledger")
    suspend fun countClips(): Int

    @Query("UPDATE clip_ledger SET uploadStatus = 'UPLOADED', telegramMessageId = :msgId, telegramChatId = :chatId, telegramThreadId = :threadId, localPath = NULL WHERE id = :id")
    suspend fun updateClipTelegramUploaded(id: String, msgId: Long, chatId: String, threadId: Long)

    @Query("SELECT * FROM clip_ledger WHERE uploadStatus != 'UPLOADED' ORDER BY startedAtMs DESC LIMIT :limit")
    suspend fun getPendingBackupClips(limit: Int = 20): List<ClipLedgerEntity>

    @Query("SELECT * FROM clip_ledger WHERE uploadStatus != 'UPLOADED' AND rdtStartSec >= :minStartSec ORDER BY startedAtMs DESC LIMIT :limit")
    suspend fun getPendingBackupClipsSince(minStartSec: Long, limit: Int = 25): List<ClipLedgerEntity>

    @Query("SELECT COUNT(*) FROM clip_ledger WHERE uploadStatus != 'UPLOADED'")
    suspend fun countPendingBackupClips(): Int

    @Query("SELECT COUNT(*) FROM clip_ledger WHERE uploadStatus != 'UPLOADED' AND rdtStartSec >= :minStartSec")
    suspend fun countPendingBackupClipsSince(minStartSec: Long): Int

    @Query("UPDATE clip_ledger SET uploadStatus = 'SD_ONLY', telegramMessageId = NULL, telegramChatId = NULL, telegramThreadId = NULL")
    suspend fun clearTelegramUploadStatus()

    @Query("SELECT * FROM clip_ledger WHERE uploadStatus = 'UPLOADED' AND telegramMessageId IS NOT NULL ORDER BY startedAtMs DESC LIMIT :limit")
    fun observeRecentUploadedClips(limit: Int = 5): Flow<List<ClipLedgerEntity>>

    @Query("SELECT * FROM missing_gaps ORDER BY gapStartMs DESC")
    fun observeMissingGaps(): Flow<List<MissingGapEntity>>

    @Query("SELECT * FROM missing_gaps WHERE cameraId = :cameraId AND dateKey = :dateKey ORDER BY gapStartMs ASC")
    suspend fun getGapsForCameraAndDate(cameraId: String, dateKey: String): List<MissingGapEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertGaps(gaps: List<MissingGapEntity>)

    @Query("DELETE FROM missing_gaps WHERE cameraId = :cameraId")
    suspend fun deleteGapsForCamera(cameraId: String)

    @Query("SELECT * FROM pacer_state WHERE id = 1")
    fun observePacerState(): Flow<PacerStateEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPacerState(state: PacerStateEntity)

    @Query("SELECT * FROM fgs_runtime_ledger ORDER BY startedAtMs DESC LIMIT 20")
    fun observeFgsLedger(): Flow<List<FgsRuntimeLedgerEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFgsEntry(entry: FgsRuntimeLedgerEntity)

    @Query("SELECT * FROM ptz_presets WHERE cameraId = :cameraId ORDER BY isHome DESC, createdAtMs ASC")
    fun observePtzPresets(cameraId: String): Flow<List<PtzPresetEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPtzPreset(preset: PtzPresetEntity)

    @Query("UPDATE ptz_presets SET isHome = 0 WHERE cameraId = :cameraId AND isHome = 1")
    suspend fun clearHomePresetForCamera(cameraId: String)

    @Query("DELETE FROM ptz_presets WHERE id = :id")
    suspend fun deletePtzPreset(id: String)
}
