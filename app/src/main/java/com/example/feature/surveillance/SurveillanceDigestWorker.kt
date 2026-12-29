package com.example.feature.surveillance

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.MiCamApp
import com.example.core.ai.GeminiApiException
import com.example.core.data.db.SurveillanceSummaryEntity
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.TraceTag
import org.json.JSONArray
import java.io.File
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * WorkManager worker for automatic Free-Tier Gemini digests:
 * - `HOURLY`: runs ONLY if >= 1 notable event occurred in the previous hour (0 API calls when quiet!).
 * - `DAILY`: runs once per day near user's chosen IST time (default `9:00 PM IST`).
 */
class SurveillanceDigestWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val scopeName = inputData.getString(KEY_SCOPE) ?: SCOPE_HOURLY
        val app = applicationContext as? MiCamApp ?: return Result.success()
        val repo = app.repository
        val engine = repo.surveillanceEngine ?: return Result.success()
        val prefs = repo.currentPrefsSnapshot()

        val enabled = if (scopeName == SCOPE_DAILY) prefs.geminiDailyDigestEnabled else prefs.geminiHourlyDigestEnabled
        if (!enabled || prefs.geminiApiKey.isBlank()) return Result.success()

        val nowMs = System.currentTimeMillis()
        val startMs = if (scopeName == SCOPE_DAILY) nowMs - 86_400_000L else nowMs - 3_600_000L

        val (logText, events) = engine.buildStructuredEventLog(startMs, nowMs, "BOTH")
        val hasNotable = events.any { it.kind != SurveillanceKind.MOTION.name }
        if (scopeName == SCOPE_HOURLY && !hasNotable) {
            // Strict Free-Tier rule: 0 API calls during quiet hours
            ConnectionTraceLog.info(TraceTag.AI, "Hourly digest skipped (0 notable events — 0 API calls)")
            return Result.success()
        }
        if (events.isEmpty()) return Result.success()

        val check = engine.quotaGuard.canMakeRequest(
            storedCount = prefs.geminiUsageCount,
            storedWindowKey = prefs.geminiUsageWindowKey,
            dailyCap = prefs.geminiDailyRpdCap,
            minSpacingSec = prefs.geminiMinSpacingSec,
            lastQuotaError = prefs.geminiLastQuotaError,
            nowMs = nowMs
        )
        if (check is GeminiQuotaGuard.CheckResult.Denied) {
            ConnectionTraceLog.info(TraceTag.AI, "$scopeName digest skipped: ${check.reason}")
            return Result.success()
        }

        val thumbs = events
            .filter { it.snapshotPath.isNotBlank() && it.kind != SurveillanceKind.MOTION.name }
            .distinctBy { it.label + "|" + it.zoneName }
            .take(4)
            .map { File(it.snapshotPath) }

        engine.quotaGuard.markRequestSent(nowMs)
        engine.recordGeminiUsageAttempt(1)
        val res = engine.geminiClient.generateSummary(
            apiKey = prefs.geminiApiKey,
            model = prefs.geminiModel,
            scopeTitle = "$scopeName Digest (${ZoneAndCoordMapper.formatShortDateTimeIst(startMs)} – ${ZoneAndCoordMapper.formatShortDateTimeIst(nowMs)})",
            structuredEventLog = logText,
            thumbnailFiles = thumbs,
            maxThumbnails = 4
        )
        res.onSuccess { text ->
            repo.surveillanceRepository?.saveSummary(
                SurveillanceSummaryEntity(
                    id = "sum_${scopeName.lowercase()}_$nowMs",
                    scope = scopeName,
                    startMs = startMs,
                    endMs = nowMs,
                    cameraFilter = "BOTH",
                    summaryText = text,
                    notableEventIdsJson = JSONArray(events.take(12).map { it.id }).toString(),
                    modelUsed = prefs.geminiModel,
                    createdAtMs = nowMs
                )
            )
            ConnectionTraceLog.ok(TraceTag.AI, "$scopeName digest saved")
        }.onFailure { err ->
            if (err is GeminiApiException && err.isRateLimited) {
                engine.markGeminiQuotaExhausted429()
            }
        }
        return Result.success()
    }

    companion object {
        const val KEY_SCOPE = "digest_scope"
        const val SCOPE_HOURLY = "HOURLY"
        const val SCOPE_DAILY = "DAILY"
        private const val WORK_HOURLY = "micam_surv_hourly_digest"
        private const val WORK_DAILY = "micam_surv_daily_digest"

        fun syncSchedules(
            context: Context,
            hourlyEnabled: Boolean,
            dailyEnabled: Boolean,
            dailyHourIst: Int,
            dailyMinuteIst: Int
        ) {
            val wm = WorkManager.getInstance(context)
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            if (hourlyEnabled) {
                val req = PeriodicWorkRequestBuilder<SurveillanceDigestWorker>(1, TimeUnit.HOURS)
                    .setConstraints(constraints)
                    .setInputData(workDataOf(KEY_SCOPE to SCOPE_HOURLY))
                    .build()
                wm.enqueueUniquePeriodicWork(WORK_HOURLY, ExistingPeriodicWorkPolicy.UPDATE, req)
            } else {
                wm.cancelUniqueWork(WORK_HOURLY)
            }

            if (dailyEnabled) {
                val initialDelayMs = computeDelayUntilNextIstTime(dailyHourIst, dailyMinuteIst)
                val req = PeriodicWorkRequestBuilder<SurveillanceDigestWorker>(24, TimeUnit.HOURS)
                    .setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
                    .setConstraints(constraints)
                    .setInputData(workDataOf(KEY_SCOPE to SCOPE_DAILY))
                    .build()
                wm.enqueueUniquePeriodicWork(WORK_DAILY, ExistingPeriodicWorkPolicy.UPDATE, req)
            } else {
                wm.cancelUniqueWork(WORK_DAILY)
            }
        }

        private fun computeDelayUntilNextIstTime(hour: Int, minute: Int): Long {
            val tz = TimeZone.getTimeZone("Asia/Kolkata")
            val now = Calendar.getInstance(tz)
            val target = Calendar.getInstance(tz).apply {
                set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
                set(Calendar.MINUTE, minute.coerceIn(0, 59))
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (timeInMillis <= now.timeInMillis + 60_000L) {
                    add(Calendar.DAY_OF_MONTH, 1)
                }
            }
            return (target.timeInMillis - now.timeInMillis).coerceAtLeast(60_000L)
        }
    }
}
