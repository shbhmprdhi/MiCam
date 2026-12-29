package com.example.feature.surveillance

import android.content.Context
import android.graphics.Bitmap
import com.example.core.data.db.ClipLedgerEntity
import com.example.core.data.db.MiCamDao
import com.example.core.data.db.MissingGapEntity
import com.example.core.data.db.SurveillanceDao
import com.example.core.data.db.SurveillanceEventEntity
import com.example.core.data.db.SurveillanceSummaryEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Calendar
import java.util.TimeZone

/**
 * Storage coordinator for Surveillance events, summaries, unmarked `640x360` snapshots,
 * retention pruning (7/14 days), and deterministic local red-flag analysis.
 */
class SurveillanceRepository(
    private val context: Context,
    private val surveillanceDao: SurveillanceDao,
    private val micamDao: MiCamDao
) {
    private val snapsRoot = File(context.filesDir, "surveillance_snaps")

    val recentEvents: Flow<List<SurveillanceEventEntity>> = surveillanceDao.observeRecentEvents(250)
    val summaries: Flow<List<SurveillanceSummaryEntity>> = surveillanceDao.observeSummaries(60)

    fun observeEventsForCameraAndDay(cameraDid: String, dateKeyIst: String): Flow<List<SurveillanceEventEntity>> {
        val (startMs, endMs) = dayBoundsIst(dateKeyIst)
        return surveillanceDao.observeEventsForCameraAndRange(cameraDid, startMs, endMs)
    }

    suspend fun saveEvent(event: SurveillanceEventEntity) = withContext(Dispatchers.IO) {
        surveillanceDao.upsertEvent(event)
    }

    suspend fun updateEventDuration(eventId: String, durationSec: Int) = withContext(Dispatchers.IO) {
        surveillanceDao.updateEventDuration(eventId, durationSec)
    }

    suspend fun updateEventLink(eventId: String, linkedEventId: String) = withContext(Dispatchers.IO) {
        surveillanceDao.updateEventLink(eventId, linkedEventId)
    }

    suspend fun updateEventAiAnnotation(
        eventId: String,
        aiTag: String?,
        aiAction: String?,
        aiSuspicious: Boolean,
        aiNote: String?
    ) = withContext(Dispatchers.IO) {
        surveillanceDao.updateEventAiAnnotation(eventId, aiTag, aiAction, aiSuspicious, aiNote)
    }

    suspend fun saveSummary(summary: SurveillanceSummaryEntity) = withContext(Dispatchers.IO) {
        surveillanceDao.upsertSummary(summary)
    }

    suspend fun getEventsInRange(
        startMs: Long,
        endMs: Long,
        cameraDid: String? = null
    ): List<SurveillanceEventEntity> = withContext(Dispatchers.IO) {
        if (!cameraDid.isNullOrBlank()) {
            surveillanceDao.getEventsForCameraInRange(cameraDid, startMs, endMs)
        } else {
            surveillanceDao.getEventsInRange(startMs, endMs)
        }
    }

    suspend fun getEventsByIds(ids: List<String>): List<SurveillanceEventEntity> = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) emptyList() else surveillanceDao.getEventsByIds(ids.take(8))
    }

    suspend fun getEventById(id: String): SurveillanceEventEntity? = withContext(Dispatchers.IO) {
        surveillanceDao.getEventById(id)
    }

    suspend fun deleteEvent(event: SurveillanceEventEntity) = withContext(Dispatchers.IO) {
        if (event.snapshotPath.isNotBlank()) {
            runCatching { File(event.snapshotPath).delete() }
        }
        surveillanceDao.deleteEventById(event.id)
    }

    /**
     * Saves an unmarked `640x360` JPEG snapshot at `filesDir/surveillance_snaps/<cam>/<YYYY-MM-DD>/<ts>.jpg`.
     */
    suspend fun saveSnapshotJpeg(
        cameraKey: String,
        timestampMs: Long,
        bitmap: Bitmap
    ): String = withContext(Dispatchers.IO) {
        val safeCam = cameraKey.lowercase().replace(Regex("[^a-z0-9_-]"), "_").ifBlank { "cam" }
        val dayKey = ZoneAndCoordMapper.formatDateKeyIst(timestampMs)
        val dir = File(snapsRoot, "$safeCam/$dayKey").apply { mkdirs() }
        val outFile = File(dir, "$timestampMs.jpg")
        val scaled = if (bitmap.width > 640 || bitmap.height > 360) {
            Bitmap.createScaledBitmap(bitmap, 640, 360, true)
        } else {
            bitmap
        }
        try {
            FileOutputStream(outFile).use { fos ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 82, fos)
                fos.flush()
            }
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
        outFile.absolutePath
    }

    /**
     * Prunes events, snapshot files, and stale summaries older than [retentionDays] (7 or 14 days).
     */
    suspend fun pruneOldData(retentionDays: Int): Int = withContext(Dispatchers.IO) {
        val days = retentionDays.coerceIn(7, 30)
        val cutoffMs = System.currentTimeMillis() - days * 86_400_000L
        val oldEvents = surveillanceDao.getEventsOlderThan(cutoffMs)
        oldEvents.forEach { ev ->
            if (ev.snapshotPath.isNotBlank()) {
                runCatching { File(ev.snapshotPath).delete() }
            }
        }
        val deleted = surveillanceDao.deleteEventsOlderThan(cutoffMs)
        surveillanceDao.deleteSummariesOlderThan(System.currentTimeMillis() - 60L * 86_400_000L)
        // Clean empty date folders
        snapsRoot.listFiles()?.forEach { camDir ->
            camDir.listFiles()?.forEach { dateDir ->
                if (dateDir.isDirectory && dateDir.listFiles().isNullOrEmpty()) {
                    runCatching { dateDir.delete() }
                }
            }
        }
        deleted
    }

    suspend fun findMatchingRdtClip(cameraId: String, timestampMs: Long): ClipLedgerEntity? =
        withContext(Dispatchers.IO) {
            val sec = timestampMs / 1000L
            val dateKey = ZoneAndCoordMapper.formatDateKeyIst(timestampMs)
            val clips = micamDao.getClipsForCameraAndDate(cameraId, dateKey)
            clips.firstOrNull { clip ->
                val end = clip.rdtStartSec + clip.durationSec.coerceAtLeast(60)
                sec in (clip.rdtStartSec - 15L)..(end + 15L)
            } ?: clips.minByOrNull { kotlin.math.abs(it.rdtStartSec - sec) }
                ?.takeIf { kotlin.math.abs(it.rdtStartSec - sec) <= 180L }
        }

    suspend fun getRdtGapsInRange(cameraId: String, startMs: Long, endMs: Long): List<MissingGapEntity> =
        withContext(Dispatchers.IO) {
            val dateKey = ZoneAndCoordMapper.formatDateKeyIst(startMs)
            micamDao.getGapsForCameraAndDate(cameraId, dateKey)
                .filter { (it.gapEndMs - it.gapStartMs) > 90_000L && it.gapStartMs <= endMs && it.gapEndMs >= startMs }
        }

    /**
     * Deterministic local red-flag check surfaced BEFORE any Gemini Q&A call when user asks
     * `"Anything suspicious?"`:
     * - Late-night person (`23:00–05:00 IST`)
     * - Loitering (`durationSec > 60`)
     * - Cross-camera movement (`CROSS_CAM`)
     * - AI-flagged suspicious events
     * - RDT 6 offline gaps >90s
     */
    suspend fun computeLocalRedFlags(startMs: Long, endMs: Long): List<RedFlagFinding> =
        withContext(Dispatchers.IO) {
            val events = surveillanceDao.getEventsInRange(startMs, endMs)
            val findings = mutableListOf<RedFlagFinding>()
            val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata"))

            for (ev in events) {
                cal.timeInMillis = ev.timestampMs
                val hour = cal.get(Calendar.HOUR_OF_DAY)
                val isLateNight = hour >= 23 || hour < 5
                when {
                    ev.kind == SurveillanceKind.CROSS_CAM.name -> findings += RedFlagFinding(
                        eventId = ev.id,
                        title = "Cross-Camera Person Link",
                        detail = "${ev.label} at ${ZoneAndCoordMapper.formatTimeIst(ev.timestampMs)}",
                        timestampMs = ev.timestampMs
                    )
                    ev.aiSuspicious -> findings += RedFlagFinding(
                        eventId = ev.id,
                        title = "AI-Flagged Suspicious Activity",
                        detail = "${ev.aiTag ?: ev.label}: ${ev.aiNote.orEmpty().ifBlank { ev.zoneName }}",
                        timestampMs = ev.timestampMs
                    )
                    ev.label.equals("person", ignoreCase = true) && isLateNight -> findings += RedFlagFinding(
                        eventId = ev.id,
                        title = "Late-Night Person (${ZoneAndCoordMapper.formatTimeIst(ev.timestampMs)})",
                        detail = "Detected in ${ev.zoneName} during 23:00–05:00 IST window",
                        timestampMs = ev.timestampMs
                    )
                    ev.label.equals("person", ignoreCase = true) && ev.durationSec > 60 -> findings += RedFlagFinding(
                        eventId = ev.id,
                        title = "Extended Loitering (${ev.durationSec}s)",
                        detail = "Person lingered in ${ev.zoneName}",
                        timestampMs = ev.timestampMs
                    )
                }
            }

            // Include RDT 6 offline gaps > 90s
            for (camId in listOf("groundfloor", "mainfloor")) {
                val gaps = getRdtGapsInRange(camId, startMs, endMs)
                for (g in gaps) {
                    val mins = ((g.gapEndMs - g.gapStartMs) / 60_000L).coerceAtLeast(1L)
                    findings += RedFlagFinding(
                        eventId = null,
                        title = "SD Recording Gap (${mins}m)",
                        detail = "${g.cameraId} offline ${ZoneAndCoordMapper.formatTimeIst(g.gapStartMs)}–${ZoneAndCoordMapper.formatTimeIst(g.gapEndMs)}",
                        timestampMs = g.gapStartMs
                    )
                }
            }

            findings.sortedByDescending { it.timestampMs }.take(12)
        }

    private fun dayBoundsIst(dateKeyIst: String): Pair<Long, Long> {
        val parts = dateKeyIst.split("-")
        if (parts.size != 3) {
            val now = System.currentTimeMillis()
            return (now - 86_400_000L) to now
        }
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata")).apply {
            clear()
            set(parts[0].toIntOrNull() ?: 2026, (parts[1].toIntOrNull() ?: 1) - 1, parts[2].toIntOrNull() ?: 1, 0, 0, 0)
        }
        val start = cal.timeInMillis
        val end = start + 86_400_000L - 1L
        return start to end
    }
}
