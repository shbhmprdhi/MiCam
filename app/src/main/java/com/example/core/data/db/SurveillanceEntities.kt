package com.example.core.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "surveillance_events",
    indices = [
        Index(value = ["timestampMs"]),
        Index(value = ["cameraDid", "timestampMs"]),
        Index(value = ["kind"])
    ]
)
data class SurveillanceEventEntity(
    @PrimaryKey val id: String,
    val cameraDid: String,
    val timestampMs: Long,
    /** "MOTION" | "OBJECT" | "CROSS_CAM" */
    val kind: String,
    val label: String,
    val confidence: Float,
    val bboxNormJson: String,
    val motionCentroidJson: String,
    val zoneName: String,
    val snapshotPath: String,
    val durationSec: Int,
    val linkedEventId: String? = null,
    val aiTag: String? = null,
    val aiAction: String? = null,
    val aiSuspicious: Boolean = false,
    val aiNote: String? = null,
    val linkedRdtClipTs: Long? = null
)

@Entity(
    tableName = "surveillance_summaries",
    indices = [
        Index(value = ["createdAtMs"]),
        Index(value = ["scope", "startMs"])
    ]
)
data class SurveillanceSummaryEntity(
    @PrimaryKey val id: String,
    /** "HOURLY" | "DAILY" | "CUSTOM" */
    val scope: String,
    val startMs: Long,
    val endMs: Long,
    val cameraFilter: String,
    val summaryText: String,
    val notableEventIdsJson: String,
    val modelUsed: String,
    val createdAtMs: Long
)
