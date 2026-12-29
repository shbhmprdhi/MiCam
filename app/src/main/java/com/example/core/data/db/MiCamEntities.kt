package com.example.core.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "cameras")
data class CameraEntity(
    @PrimaryKey val id: String,
    val displayName: String,
    val model: String,
    val firmware: String,
    val missVersion: String,
    val vendor: String,
    val lanIp: String,
    val nightMode: String,
    val sdUsedGb: Float,
    val sdTotalGb: Float,
    val retentionDaysLeft: Int
)

@Entity(tableName = "topics")
data class TopicEntity(
    @PrimaryKey val id: String,
    val name: String,
    val threadId: Long,
    val cameraId: String?
)

@Entity(tableName = "clip_ledger")
data class ClipLedgerEntity(
    @PrimaryKey val id: String,
    val cameraId: String,
    val cameraName: String,
    val eventType: String,
    val startedAtMs: Long,
    val durationSec: Int,
    val sizeMb: Float,
    val timeLabel: String,
    val faststartVerified: Boolean,
    val uploadStatus: String,
    val telegramMessageId: Long? = null,
    val cameraDid: String = "",
    val rdtStartSec: Long = 0L,
    val dateKey: String = "",
    val hourOfDay: Int = 0,
    val opaqueFlags: Int = 0,
    val localPath: String? = null,
    val sha256: String? = null,
    val codecTag: String? = null,
    val telegramChatId: String? = null,
    val telegramThreadId: Long? = null
)

@Entity(tableName = "missing_gaps")
data class MissingGapEntity(
    @PrimaryKey val id: String,
    val cameraId: String,
    val gapStartMs: Long,
    val gapEndMs: Long,
    val reason: String,
    val resolved: Boolean = false,
    val cameraDid: String = "",
    val dateKey: String = ""
)

@Entity(tableName = "pacer_state")
data class PacerStateEntity(
    @PrimaryKey val id: Int = 1,
    val lastUploadAtMs: Long,
    val backoffSeconds: Int,
    val queuedBytesMb: Float,
    val uploadedTodayMb: Float
)

@Entity(tableName = "fgs_runtime_ledger")
data class FgsRuntimeLedgerEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startedAtMs: Long,
    val stoppedAtMs: Long? = null,
    val mode: String,
    val bytesTransferred: Long = 0L
)

@Entity(tableName = "ptz_presets")
data class PtzPresetEntity(
    @PrimaryKey val id: String,
    val cameraId: String,
    val name: String,
    val angle: Int,
    val elevation: Int,
    val isHome: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis()
)
