package com.example.core.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SurveillanceDao {

    @Query("SELECT * FROM surveillance_events ORDER BY timestampMs DESC LIMIT :limit")
    fun observeRecentEvents(limit: Int = 250): Flow<List<SurveillanceEventEntity>>

    @Query("SELECT * FROM surveillance_events WHERE cameraDid = :cameraDid AND timestampMs BETWEEN :startMs AND :endMs ORDER BY timestampMs ASC")
    fun observeEventsForCameraAndRange(
        cameraDid: String,
        startMs: Long,
        endMs: Long
    ): Flow<List<SurveillanceEventEntity>>

    @Query("SELECT * FROM surveillance_events WHERE timestampMs BETWEEN :startMs AND :endMs ORDER BY timestampMs ASC")
    suspend fun getEventsInRange(startMs: Long, endMs: Long): List<SurveillanceEventEntity>

    @Query("SELECT * FROM surveillance_events WHERE cameraDid = :cameraDid AND timestampMs BETWEEN :startMs AND :endMs ORDER BY timestampMs ASC")
    suspend fun getEventsForCameraInRange(
        cameraDid: String,
        startMs: Long,
        endMs: Long
    ): List<SurveillanceEventEntity>

    @Query("SELECT * FROM surveillance_events WHERE id IN (:ids) ORDER BY timestampMs ASC")
    suspend fun getEventsByIds(ids: List<String>): List<SurveillanceEventEntity>

    @Query("SELECT * FROM surveillance_events WHERE id = :id LIMIT 1")
    suspend fun getEventById(id: String): SurveillanceEventEntity?

    @Query("SELECT * FROM surveillance_events WHERE timestampMs < :cutoffMs")
    suspend fun getEventsOlderThan(cutoffMs: Long): List<SurveillanceEventEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEvent(event: SurveillanceEventEntity)

    @Query(
        """
        UPDATE surveillance_events
        SET aiTag = :aiTag,
            aiAction = :aiAction,
            aiSuspicious = :aiSuspicious,
            aiNote = :aiNote
        WHERE id = :eventId
        """
    )
    suspend fun updateEventAiAnnotation(
        eventId: String,
        aiTag: String?,
        aiAction: String?,
        aiSuspicious: Boolean,
        aiNote: String?
    )

    @Query("UPDATE surveillance_events SET durationSec = :durationSec WHERE id = :eventId")
    suspend fun updateEventDuration(eventId: String, durationSec: Int)

    @Query("UPDATE surveillance_events SET linkedEventId = :linkedId WHERE id = :eventId")
    suspend fun updateEventLink(eventId: String, linkedId: String)

    @Query("UPDATE surveillance_events SET linkedRdtClipTs = :rdtClipTs WHERE id = :eventId")
    suspend fun updateEventRdtClipLink(eventId: String, rdtClipTs: Long)

    @Query("DELETE FROM surveillance_events WHERE timestampMs < :cutoffMs")
    suspend fun deleteEventsOlderThan(cutoffMs: Long): Int

    @Query("DELETE FROM surveillance_events WHERE id = :id")
    suspend fun deleteEventById(id: String)

    @Query("SELECT * FROM surveillance_summaries ORDER BY createdAtMs DESC LIMIT :limit")
    fun observeSummaries(limit: Int = 60): Flow<List<SurveillanceSummaryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSummary(summary: SurveillanceSummaryEntity)

    @Query("DELETE FROM surveillance_summaries WHERE createdAtMs < :cutoffMs")
    suspend fun deleteSummariesOlderThan(cutoffMs: Long): Int
}
