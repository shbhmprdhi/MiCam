package com.example.core.telegram

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import com.example.R
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.TraceLevel
import com.example.core.protocol.TraceTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Android 16 (and API 34+) User-Initiated Data Transfer (UIDT) JobService for Telegram Vault uploads.
 * Replaces legacy `dataSync` FGS with `setUserInitiated(true)` + `setNotification(...)` and logs
 * `JobParameters.stopReason` cleanly inside `onStopJob`.
 */
class TelegramUploadJobService : JobService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        ensureNotificationChannel(this)
        com.example.core.background.BackgroundActivityCoordinator.setModuleActive(
            this,
            com.example.core.background.BackgroundActivityCoordinator.Module.TELEGRAM_BACKUP,
            "preparing"
        )
        val initialNotification = com.example.core.background.BackgroundActivityCoordinator.buildConsolidatedNotification(
            this,
            fallbackText = "Telegram Backup"
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                setNotification(
                    params,
                    com.example.core.background.BackgroundActivityCoordinator.NOTIFICATION_ID,
                    initialNotification,
                    JOB_END_NOTIFICATION_POLICY_REMOVE
                )
            }
        }
        ConnectionTraceLog.append(TraceTag.TG, TraceLevel.INFO, "UIDT backup job started (jobId=${params.jobId})")

        val manager = activeManagerRef
        if (manager == null) {
            ConnectionTraceLog.append(TraceTag.TG, TraceLevel.WARN, "UIDT job aborted: VaultManager unavailable")
            jobFinished(params, false)
            return false
        }

        activeJob = serviceScope.launch {
            val shouldReschedule = try {
                manager.runSingleLaneBackupPass { label, pct ->
                    val detail = if (pct in 0..100) "$label ($pct%)" else label
                    com.example.core.background.BackgroundActivityCoordinator.setModuleActive(
                        this@TelegramUploadJobService,
                        com.example.core.background.BackgroundActivityCoordinator.Module.TELEGRAM_BACKUP,
                        detail
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        val notif = com.example.core.background.BackgroundActivityCoordinator.buildConsolidatedNotification(
                            this@TelegramUploadJobService,
                            fallbackText = "Telegram Backup ($detail)"
                        )
                        runCatching {
                            setNotification(
                                params,
                                com.example.core.background.BackgroundActivityCoordinator.NOTIFICATION_ID,
                                notif,
                                JOB_END_NOTIFICATION_POLICY_REMOVE
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                ConnectionTraceLog.append(
                    TraceTag.TG,
                    TraceLevel.WARN,
                    "UIDT job error: ${TelegramRedactor.sanitize(t.message ?: t.javaClass.simpleName)}"
                )
                false
            }
            com.example.core.background.BackgroundActivityCoordinator.setModuleInactive(
                this@TelegramUploadJobService,
                com.example.core.background.BackgroundActivityCoordinator.Module.TELEGRAM_BACKUP
            )
            jobFinished(params, shouldReschedule)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val reason = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) params.stopReason else -1
        ConnectionTraceLog.append(
            TraceTag.TG,
            TraceLevel.WARN,
            "UIDT backup job stopped (jobId=${params.jobId}, stopReason=$reason)"
        )
        com.example.core.background.BackgroundActivityCoordinator.setModuleInactive(
            this,
            com.example.core.background.BackgroundActivityCoordinator.Module.TELEGRAM_BACKUP
        )
        activeManagerRef?.pauseBackup()
        activeJob?.cancel()
        return false
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val JOB_ID = 4401
        private const val CHANNEL_ID = "micam_vault_uidt"
        private const val NOTIFICATION_ID = 4402

        @Volatile
        private var activeManagerRef: TelegramVaultManager? = null

        fun attachManager(manager: TelegramVaultManager) {
            activeManagerRef = manager
        }

        fun scheduleUidtBackup(context: Context, estimatedUploadBytes: Long = 16_000_000L): Boolean {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
                ?: return false
            val component = ComponentName(context, TelegramUploadJobService::class.java)
            val netReq = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                .build()

            val builder = JobInfo.Builder(JOB_ID, component)
                .setRequiredNetwork(netReq)
                .setPersisted(false)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                builder.setEstimatedNetworkBytes(
                    1_048_576L,
                    estimatedUploadBytes.coerceAtLeast(1_048_576L)
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                builder.setUserInitiated(true)
            }

            val result = runCatching { scheduler.schedule(builder.build()) }.getOrDefault(JobScheduler.RESULT_FAILURE)
            val ok = result == JobScheduler.RESULT_SUCCESS
            ConnectionTraceLog.append(
                TraceTag.TG,
                if (ok) TraceLevel.INFO else TraceLevel.WARN,
                "Scheduled UIDT backup job ok=$ok (est=${estimatedUploadBytes / 1024}KB)"
            )
            return ok
        }

        fun cancelUidtBackup(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            runCatching { scheduler.cancel(JOB_ID) }
        }

        private fun ensureNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Vault Cloud Backup",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Shows progress for user-initiated private Telegram vault uploads"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }

        private fun buildTransferNotification(context: Context, title: String, text: String): Notification {
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }
            return builder
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build()
        }
    }
}
