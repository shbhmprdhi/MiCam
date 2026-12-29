package com.example.feature.widgets

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MiCamApp
import com.example.R
import com.example.core.data.StartupPerfTracker
import com.example.core.data.datastore.FastBootCache
import com.example.core.stream.GreenFrameDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Connected-device foreground service that powers inline ~1-2 fps live 360p feeds directly
 * inside MiCam home-screen widgets using compact `RGB_565` RemoteViews pushes.
 *
 * Guarantees:
 * - Immediate `startForeground(..., FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)` inside `onStartCommand`.
 * - Reuses an active `StreamEngine` TextureView frame when open; otherwise decodes offscreen via
 *   `ImageReader(YUV_420_888)` directly into `RGB_565` (320×180 / 480×270).
 * - Skips blank/solid-green frames via `GreenFrameDetector`.
 * - Auto-stops on `ACTION_SCREEN_OFF`, 5-minute inactivity cap, all widgets stopped/deleted, or `wlan1` drop.
 */
class WidgetLiveFeedService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeWidgets = ConcurrentHashMap<Int, String>() // appWidgetId -> did
    private val offscreenReaders = ConcurrentHashMap<String, OffscreenHolder>()
    private val framesPushed = ConcurrentHashMap<String, AtomicInteger>()
    private val bytesPushed = ConcurrentHashMap<String, AtomicLong>()
    private val startMsByCam = ConcurrentHashMap<String, Long>()
    private var readerThread: HandlerThread? = null
    private var readerHandler: Handler? = null
    private var loopJob: Job? = null
    private var watchdogJob: Job? = null
    private var screenReceiverRegistered = false

    private data class OffscreenHolder(
        val cameraId: String,
        val reader: ImageReader,
        @Volatile var latestBitmap: Bitmap? = null
    )

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                shutdownAll("screen_off")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        readerThread = HandlerThread("widget-ir").apply { start() }
        readerHandler = Handler(readerThread!!.looper)
        runCatching {
            ContextCompat.registerReceiver(
                this,
                screenOffReceiver,
                IntentFilter(Intent.ACTION_SCREEN_OFF),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            screenReceiverRegistered = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Immediate startForeground (<5s rule) before any IO work
        val notif = com.example.core.background.BackgroundActivityCoordinator.buildConsolidatedNotification(
            this,
            fallbackText = "Live Widget"
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                startForeground(
                    com.example.core.background.BackgroundActivityCoordinator.NOTIFICATION_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            }.onFailure {
                startForeground(com.example.core.background.BackgroundActivityCoordinator.NOTIFICATION_ID, notif)
            }
        } else {
            startForeground(com.example.core.background.BackgroundActivityCoordinator.NOTIFICATION_ID, notif)
        }

        val action = intent?.action ?: ACTION_START_FEED
        val widgetId = intent?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            ?: AppWidgetManager.INVALID_APPWIDGET_ID
        val did = intent?.getStringExtra(MiCamApp.EXTRA_CAMERA_DID).orEmpty()

        when (action) {
            ACTION_STOP_ALL -> {
                shutdownAll(intent?.getStringExtra(EXTRA_REASON) ?: "user")
                return START_NOT_STICKY
            }
            ACTION_STOP_FEED -> {
                if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    val removedDid = activeWidgets.remove(widgetId) ?: did
                    WidgetPrefs.setWidgetLive(this, widgetId, false)
                    pushFinalPausedFrame(widgetId)
                    logStopForCam(removedDid, "user")
                }
                if (activeWidgets.isEmpty()) {
                    shutdownAll("user")
                }
                return START_NOT_STICKY
            }
            ACTION_START_FEED -> {
                if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID || did.isBlank()) {
                    if (activeWidgets.isEmpty()) shutdownAll("error")
                    return START_NOT_STICKY
                }
                StartupPerfTracker.markLaunchSourceIfWarm("widget_inline_feed", did)
                activeWidgets[widgetId] = did
                WidgetPrefs.setWidgetLive(this, widgetId, true)
                startMsByCam.putIfAbsent(did, System.currentTimeMillis())
                framesPushed.putIfAbsent(did, AtomicInteger(0))
                bytesPushed.putIfAbsent(did, AtomicLong(0L))
                val camName = WidgetPrefs.getBoundName(this, widgetId)
                StartupPerfTracker.logWidgetInlineFeed(camName, "start", "user")

                // Paint immediate "Connecting..." state
                pushWidgetFrame(widgetId, null, isLive = true, fps = 0f, statusOverride = "Connecting…")

                ensureLoopsRunning()
                com.example.core.background.BackgroundActivityCoordinator.setModuleActive(
                    this,
                    com.example.core.background.BackgroundActivityCoordinator.Module.WIDGET_LIVE_FEED,
                    "${activeWidgets.size} active"
                )
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun ensureLoopsRunning() {
        if (watchdogJob == null) {
            watchdogJob = serviceScope.launch {
                delay(MAX_LIVE_DURATION_MS)
                shutdownAll("timeout")
            }
        }
        if (loopJob?.isActive == true) return
        loopJob = serviceScope.launch {
            val app = applicationContext as MiCamApp
            val streamEngine = app.repository.streamEngine

            // Ensure only requested cameras are dialed
            activeWidgets.values.distinct().forEach { did ->
                runCatching { app.ensureSingleCameraBootForWidget(did) }
            }

            while (isActive && activeWidgets.isNotEmpty()) {
                // Check SoftAP wlan1 liveness
                if (app.networkMonitor.status.value.softApInetAddress == null) {
                    shutdownAll("error")
                    return@launch
                }

                val mgr = AppWidgetManager.getInstance(this@WidgetLiveFeedService)
                val entries = activeWidgets.entries.toList()
                for ((widgetId, did) in entries) {
                    val camId = streamEngine.resolveCameraIdByDid(did) ?: continue
                    val targetW = resolveTargetWidth(mgr, widgetId)
                    val targetH = if (targetW >= 480) 270 else 180

                    val frameBmp: Bitmap? = if (streamEngine.hasActiveTextureView(camId)) {
                        streamEngine.captureFrameBitmap(camId, targetW, targetH)?.let { convertToRgb565(it) }
                    } else {
                        val holder = ensureOffscreenReader(camId, targetW, targetH, app)
                        holder.latestBitmap
                    }

                    if (frameBmp != null && !frameBmp.isRecycled) {
                        if (!isMostlyGreen(frameBmp)) {
                            val count = framesPushed.getOrPut(did) { AtomicInteger(0) }.incrementAndGet()
                            bytesPushed.getOrPut(did) { AtomicLong(0L) }.addAndGet(frameBmp.byteCount.toLong())
                            val elapsedSec = ((System.currentTimeMillis() - (startMsByCam[did] ?: System.currentTimeMillis())) / 1000f)
                                .coerceAtLeast(1f)
                            val fps = (count / elapsedSec).coerceIn(0.4f, 2.0f)
                            pushWidgetFrame(widgetId, frameBmp, isLive = true, fps = fps)
                        }
                    }
                }
                delay(PUSH_INTERVAL_MS)
            }
        }
    }

    private fun ensureOffscreenReader(cameraId: String, w: Int, h: Int, app: MiCamApp): OffscreenHolder {
        offscreenReaders[cameraId]?.let { return it }
        val reader = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 2)
        val holder = OffscreenHolder(cameraId, reader)
        reader.setOnImageAvailableListener({ ir ->
            val img = runCatching { ir.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                val bmp = yuv420ToRgb565(img, w, h)
                if (bmp != null && !isMostlyGreen(bmp)) {
                    holder.latestBitmap = bmp
                }
            } finally {
                runCatching { img.close() }
            }
        }, readerHandler)
        offscreenReaders[cameraId] = holder
        val ladder = app.repository.getDecoderLadder(cameraId)
        ladder.bindSurface(reader.surface, w, h)
        return holder
    }

    private fun resolveTargetWidth(mgr: AppWidgetManager, widgetId: Int): Int {
        val opts = mgr.getAppWidgetOptions(widgetId)
        val minW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 160)
        return if (minW >= 250) 480 else 320
    }

    private fun pushWidgetFrame(
        widgetId: Int,
        bitmap: Bitmap?,
        isLive: Boolean,
        fps: Float,
        statusOverride: String? = null
    ) {
        val mgr = AppWidgetManager.getInstance(this)
        val views = MiCamWidgetRenderer.buildResponsiveRemoteViews(
            context = this,
            appWidgetId = widgetId,
            appWidgetManager = mgr,
            liveBitmap = bitmap,
            isLiveFeedActive = isLive,
            liveFps = fps,
            statusOverride = statusOverride
        )
        // Always push a brand-new RemoteViews (never partiallyUpdateAppWidget)
        runCatching { mgr.updateAppWidget(widgetId, views) }
    }

    private fun pushFinalPausedFrame(widgetId: Int) {
        pushWidgetFrame(widgetId, null, isLive = false, fps = 0f)
    }

    private fun shutdownAll(reason: String) {
        val ids = activeWidgets.keys.toList()
        val dids = activeWidgets.values.distinct()
        activeWidgets.clear()
        WidgetPrefs.clearAllLive(this)

        loopJob?.cancel(); loopJob = null
        watchdogJob?.cancel(); watchdogJob = null

        val app = applicationContext as? MiCamApp
        offscreenReaders.values.forEach { holder ->
            runCatching {
                app?.repository?.streamEngine?.pauseVideoForCamera(holder.cameraId)
                holder.reader.close()
            }
        }
        offscreenReaders.clear()

        for (did in dids) {
            logStopForCam(did, reason)
        }
        for (id in ids) {
            pushFinalPausedFrame(id)
        }
        com.example.core.background.BackgroundActivityCoordinator.setModuleInactive(
            this,
            com.example.core.background.BackgroundActivityCoordinator.Module.WIDGET_LIVE_FEED
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun logStopForCam(did: String, reason: String) {
        val count = framesPushed.remove(did)?.get() ?: 0
        val bytes = bytesPushed.remove(did)?.get() ?: 0L
        val started = startMsByCam.remove(did) ?: System.currentTimeMillis()
        val sec = ((System.currentTimeMillis() - started) / 1000f).coerceAtLeast(1f)
        val avgFps = if (count > 0) count / sec else 0f
        val avgKb = if (count > 0) ((bytes / count) / 1024L).toInt() else 0
        StartupPerfTracker.logWidgetInlineFeed(
            cameraName = FastBootCache.toWidgetTitleCase(did),
            event = "stop",
            reason = reason,
            avgFps = avgFps,
            avgFrameKb = avgKb
        )
    }

    private fun isMostlyGreen(bitmap: Bitmap): Boolean {
        return runCatching {
            val w = 64
            val h = 36
            val sample = Bitmap.createScaledBitmap(bitmap, w, h, false)
            val pixels = IntArray(w * h)
            sample.getPixels(pixels, 0, w, 0, 0, w, h)
            if (sample !== bitmap) sample.recycle()
            GreenFrameDetector.analyze(pixels, w, h).greenDominantRatio > 0.65f
        }.getOrDefault(false)
    }

    private fun convertToRgb565(src: Bitmap): Bitmap {
        if (src.config == Bitmap.Config.RGB_565) return src
        return src.copy(Bitmap.Config.RGB_565, false) ?: src
    }

    private fun yuv420ToRgb565(image: Image, dstW: Int, dstH: Int): Bitmap? {
        return runCatching {
            val planes = image.planes
            if (planes.size < 3) return null
            val yBuf = planes[0].buffer
            val uBuf = planes[1].buffer
            val vBuf = planes[2].buffer
            val yRowStride = planes[0].rowStride
            val uvRowStride = planes[1].rowStride
            val uvPixelStride = planes[1].pixelStride
            val srcW = image.width
            val srcH = image.height
            val out = IntArray(dstW * dstH)

            for (dy in 0 until dstH) {
                val sy = (dy * srcH) / dstH
                val yRowOff = sy * yRowStride
                val uvRowOff = (sy shr 1) * uvRowStride
                for (dx in 0 until dstW) {
                    val sx = (dx * srcW) / dstW
                    val yVal = (yBuf.get(yRowOff + sx).toInt() and 0xFF) - 16
                    val uvOff = uvRowOff + (sx shr 1) * uvPixelStride
                    val uVal = (uBuf.get(uvOff.coerceIn(0, uBuf.limit() - 1)).toInt() and 0xFF) - 128
                    val vVal = (vBuf.get(uvOff.coerceIn(0, vBuf.limit() - 1)).toInt() and 0xFF) - 128

                    val c = if (yVal < 0) 0 else yVal
                    val r = ((298 * c + 409 * vVal + 128) shr 8).coerceIn(0, 255)
                    val g = ((298 * c - 100 * uVal - 208 * vVal + 128) shr 8).coerceIn(0, 255)
                    val b = ((298 * c + 516 * uVal + 128) shr 8).coerceIn(0, 255)
                    out[dy * dstW + dx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            Bitmap.createBitmap(out, dstW, dstH, Bitmap.Config.RGB_565)
        }.getOrNull()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Live Camera Widget",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, WidgetLiveFeedService::class.java).apply {
            action = ACTION_STOP_ALL
            putExtra(EXTRA_REASON, "user")
        }
        val stopPi = PendingIntent.getService(
            this,
            401,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_widget_cam)
            .setContentTitle("MiCam Live Widget Active")
            .setContentText("Streaming local 360p preview (~1.5 fps)")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, getString(R.string.widget_stop_notification), stopPi)
            .build()
    }

    override fun onDestroy() {
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            screenReceiverRegistered = false
        }
        loopJob?.cancel()
        watchdogJob?.cancel()
        serviceScope.cancel()
        readerThread?.quitSafely()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START_FEED = "com.aistudio.micam.widget.START_FEED"
        const val ACTION_STOP_FEED = "com.aistudio.micam.widget.STOP_FEED"
        const val ACTION_STOP_ALL = "com.aistudio.micam.widget.STOP_ALL"
        const val EXTRA_REASON = "extra_reason"
        private const val CHANNEL_ID = "micam_widget_live"
        private const val NOTIF_ID = 4108
        private const val PUSH_INTERVAL_MS = 680L // ~1.5 fps
        private const val MAX_LIVE_DURATION_MS = 5 * 60 * 1000L // 5 min safety stop

        fun stopIfRunning(context: Context, reason: String) {
            runCatching {
                val intent = Intent(context, WidgetLiveFeedService::class.java).apply {
                    action = ACTION_STOP_ALL
                    putExtra(EXTRA_REASON, reason)
                }
                context.stopService(intent)
            }
        }
    }
}
