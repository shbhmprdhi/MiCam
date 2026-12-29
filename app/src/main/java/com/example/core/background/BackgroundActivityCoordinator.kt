package com.example.core.background

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.WorkManager
import com.example.MainActivity
import com.example.MiCamApp
import com.example.R
import com.example.core.telegram.TelegramUploadJobService
import com.example.feature.surveillance.SurveillanceForegroundService
import com.example.feature.widgets.WidgetLiveFeedService
import com.example.ui.StopConfirmDialogActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Coordinates the single consolidated silent ongoing notification for active background modules ONLY.
 * Normal foreground live feeds (`Home` / `QuickView2K` / `CameraControl`) NEVER register here.
 */
object BackgroundActivityCoordinator {

    enum class Module(val label: String, val isCritical: Boolean) {
        TELEGRAM_BACKUP("Telegram Backup", isCritical = true),
        SURVEILLANCE_WATCH("Surveillance Watch", isCritical = true),
        WIDGET_LIVE_FEED("Live Widget", isCritical = false),
        AI_DIGEST("AI Digest", isCritical = false)
    }

    const val CHANNEL_ID = "chowkidaar_bg_silent"
    const val NOTIFICATION_ID = 4900

    private val moduleLock = Any()
    private val activeModules = LinkedHashMap<Module, String>()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun setModuleActive(context: Context, module: Module, detail: String = "") {
        synchronized(moduleLock) {
            activeModules[module] = detail.trim()
            syncNotification(context.applicationContext)
        }
    }

    fun setModuleInactive(context: Context, module: Module) {
        synchronized(moduleLock) {
            activeModules.remove(module)
            syncNotification(context.applicationContext)
        }
    }

    fun activeSnapshot(): Map<Module, String> = synchronized(moduleLock) { activeModules.toMap() }

    fun hasCriticalActive(): Boolean = synchronized(moduleLock) { activeModules.keys.any { it.isCritical } }

    fun hasLiveStreamBackgroundModule(): Boolean = synchronized(moduleLock) {
        activeModules.containsKey(Module.SURVEILLANCE_WATCH) ||
            activeModules.containsKey(Module.WIDGET_LIVE_FEED)
    }

    fun buildConsolidatedNotification(context: Context, fallbackText: String? = null): Notification {
        ensureChannel(context)
        val openPending = PendingIntent.getActivity(
            context,
            4901,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPending = PendingIntent.getActivity(
            context,
            4902,
            Intent(context, StopConfirmDialogActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val summary = formatSummaryLine().ifBlank { fallbackText ?: "Running silently in background" }
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("MiCam · Active in background")
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "STOP", stopPending)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    fun formatSummaryLine(): String = synchronized(moduleLock) {
        if (activeModules.isEmpty()) return@synchronized ""
        Module.entries
            .filter { activeModules.containsKey(it) }
            .joinToString(" · ") { mod ->
                val detail = activeModules[mod].orEmpty()
                if (detail.isNotBlank()) "${mod.label} ($detail)" else mod.label
            }
    }

    private fun syncNotification(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val empty = synchronized(moduleLock) { activeModules.isEmpty() }
        if (empty) {
            nm.cancel(NOTIFICATION_ID)
            return
        }
        runCatching {
            nm.notify(NOTIFICATION_ID, buildConsolidatedNotification(context))
        }
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Background Activity",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Silent ongoing status for active Telegram Backup, Watch, or Live Widgets"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    /**
     * Stops every background module cleanly:
     * - Cancels active UIDT Telegram jobs and WorkManager jobs (cleans `.part` files only; preserves uploaded ledger rows)
     * - Stops WidgetLiveFeedService (reverts widgets to Play)
     * - Stops SurveillanceForegroundService (releases PARTIAL_WAKE_LOCK)
     * - Sends MISS 0x103 video_stop and closes CS2 sockets
     * - Cancels the consolidated notification
     */
    fun stopAllAndCleanup(context: Context) {
        val appContext = context.applicationContext
        val app = appContext as? MiCamApp
        val hadWidgetLiveFeed = synchronized(moduleLock) {
            val had = activeModules.containsKey(Module.WIDGET_LIVE_FEED)
            activeModules.clear()
            had
        }

        // 1. Cancel Telegram UIDT job & WorkManager tasks
        runCatching { TelegramUploadJobService.cancelUidtBackup(appContext) }
        runCatching { WorkManager.getInstance(appContext).cancelAllWork() }

        // 2. Stop WidgetLiveFeedService & revert widgets to Play (only when active to avoid background startService restrictions)
        if (hadWidgetLiveFeed) {
            runCatching {
                appContext.startService(
                    Intent(appContext, WidgetLiveFeedService::class.java)
                        .setAction(WidgetLiveFeedService.ACTION_STOP_ALL)
                        .putExtra(WidgetLiveFeedService.EXTRA_REASON, "notif_stop_all")
                )
            }
        }

        // 3. Stop SurveillanceForegroundService & release WakeLock
        runCatching {
            appContext.stopService(Intent(appContext, SurveillanceForegroundService::class.java))
        }
        runCatching {
            app?.repository?.updateSurveillanceActive(false)
            app?.repository?.surveillanceEngineIfInitialized()?.stopMonitoring()
        }

        // 4. Clean incomplete .part files (preserving completed uploaded ledger rows) + stop streams/CS2 sockets
        cleanupScope.launch {
            runCatching { deleteIncompletePartFiles(appContext) }
            runCatching { app?.repository?.pauseStreamsForBackground() }
        }

        // 5. Cancel notifications
        runCatching {
            appContext.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }

    private fun deleteIncompletePartFiles(context: Context) {
        val roots = listOf(
            File(context.filesDir, "vault_staging"),
            File(context.cacheDir, "updates")
        )
        for (root in roots) {
            if (!root.exists()) continue
            root.walkTopDown()
                .filter { it.isFile && it.name.endsWith(".part") }
                .forEach { runCatching { it.delete() } }
        }
    }
}
