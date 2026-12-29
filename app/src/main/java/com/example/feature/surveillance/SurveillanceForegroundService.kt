package com.example.feature.surveillance

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.MiCamApp
import com.example.R

/**
 * Explicit user-started Foreground Service keeping dual-camera 360p Active Surveillance alive
 * with a `PARTIAL_WAKE_LOCK` and a persistent notification featuring a quick **Stop** action.
 */
class SurveillanceForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopWatchAndSelf()
            return START_NOT_STICKY
        }

        val notif = com.example.core.background.BackgroundActivityCoordinator.buildConsolidatedNotification(
            this,
            fallbackText = "Surveillance Watch"
        )
        com.example.core.background.BackgroundActivityCoordinator.setModuleActive(
            this,
            com.example.core.background.BackgroundActivityCoordinator.Module.SURVEILLANCE_WATCH,
            "360p local"
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                com.example.core.background.BackgroundActivityCoordinator.NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(com.example.core.background.BackgroundActivityCoordinator.NOTIFICATION_ID, notif)
        }

        acquireWakeLock()
        (application as? MiCamApp)?.repository?.let { repo ->
            repo.updateSurveillanceActive(true)
            repo.surveillanceEngine?.startMonitoring()
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15/16 dataSync FGS time-limit compliance: gracefully stop instead of crashing
        stopWatchAndSelf()
    }

    override fun onDestroy() {
        com.example.core.background.BackgroundActivityCoordinator.setModuleInactive(
            this,
            com.example.core.background.BackgroundActivityCoordinator.Module.SURVEILLANCE_WATCH
        )
        (application as? MiCamApp)?.repository?.let { repo ->
            repo.updateSurveillanceActive(false)
            repo.surveillanceEngineIfInitialized()?.stopMonitoring()
        }
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopWatchAndSelf() {
        com.example.core.background.BackgroundActivityCoordinator.setModuleInactive(
            this,
            com.example.core.background.BackgroundActivityCoordinator.Module.SURVEILLANCE_WATCH
        )
        (application as? MiCamApp)?.repository?.let { repo ->
            repo.updateSurveillanceActive(false)
            repo.surveillanceEngineIfInitialized()?.stopMonitoring()
        }
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MiCam:SurveillanceWatch").apply {
            setReferenceCounted(false)
            acquire(6L * 60L * 60L * 1000L) // 6h safety cap matching dataSync FGS limit
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Home Surveillance Watch",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "Active local 360p motion and object monitoring status"
                        setShowBadge(false)
                    }
                )
            }
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            201,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            202,
            Intent(this, SurveillanceForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("MiCam Watch Active")
            .setContentText("Monitoring local 360p feeds (Tier-1 Motion + MediaPipe)")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "micam_surveillance_watch"
        const val NOTIFICATION_ID = 4401
        const val ACTION_START = "com.aistudio.micam.ACTION_SURV_START"
        const val ACTION_STOP = "com.aistudio.micam.ACTION_SURV_STOP"

        fun start(context: Context) {
            val intent = Intent(context, SurveillanceForegroundService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, SurveillanceForegroundService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
