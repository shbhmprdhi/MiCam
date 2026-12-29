package com.example.feature.widgets

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.SizeF
import android.widget.RemoteViews
import androidx.annotation.LayoutRes
import com.example.MiCamApp
import com.example.QuickPipActivity
import com.example.R
import com.example.core.data.datastore.FastBootCache
import java.io.File
import java.util.Locale

enum class WidgetTier(@LayoutRes val layoutRes: Int, val maxThumbW: Int, val maxThumbH: Int) {
    TIER_1X1(R.layout.widget_camera_1x1, 0, 0),
    TIER_2X1(R.layout.widget_camera_2x1, 320, 180),
    TIER_2X2(R.layout.widget_camera_2x2, 320, 180),
    TIER_4X2(R.layout.widget_camera_4x2, 480, 270)
}

/**
 * Pure XML `RemoteViews` builder supporting Material You dynamic tokens and
 * `RemoteViews(Map<SizeF, RemoteViews>)` across 1x1, 2x1, 2x2, and 4x2/4x3+ tiers.
 *
 * Strictly enforces RGB_565 decoding, `< 1 MB` Binder parcel ceiling, and brand-new
 * `RemoteViews` instances on every push.
 */
object MiCamWidgetRenderer {

    private const val MAX_PARCEL_BITMAP_BYTES = 520_000 // ~0.5 MB hard ceiling per frame

    fun resolveTier(widthDp: Float, heightDp: Float): WidgetTier = when {
        widthDp < 110f || heightDp < 56f -> WidgetTier.TIER_1X1
        heightDp < 110f -> WidgetTier.TIER_2X1
        widthDp >= 250f -> WidgetTier.TIER_4X2
        else -> WidgetTier.TIER_2X2
    }

    fun buildResponsiveRemoteViews(
        context: Context,
        appWidgetId: Int,
        appWidgetManager: AppWidgetManager,
        liveBitmap: Bitmap? = null,
        isLiveFeedActive: Boolean = false,
        liveFps: Float = 0f,
        statusOverride: String? = null
    ): RemoteViews {
        val app = context.applicationContext as? MiCamApp
        val fastSnap = app?.fastBootCache?.readFast()
        val boundDid = WidgetPrefs.getBoundDid(context, appWidgetId)
            ?: fastSnap?.cameras?.firstOrNull()?.did
            ?: fastSnap?.cameras?.firstOrNull()?.id
            ?: "groundfloor"
        val camMeta = fastSnap?.cameras?.firstOrNull { it.did == boundDid || it.id == boundDid }
        val titleName = FastBootCache.toWidgetTitleCase(
            camMeta?.displayName ?: WidgetPrefs.getBoundName(context, appWidgetId)
        )
        val shortName = FastBootCache.shortLabel(titleName)
        val eventHint = WidgetPrefs.getLastEventHint(context, boundDid)
        val statusText = statusOverride ?: resolveStatusText(context, isLiveFeedActive, liveFps, eventHint)
        val dotRes = resolveDotRes(statusText, isLiveFeedActive)

        val fallbackThumb = if (liveBitmap == null) {
            val snapPath = app?.fastBootCache?.snapshotPathForDid(boundDid)
            snapPath?.let { loadRgb565Snapshot(it, 320, 180) }
        } else null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            @Suppress("DEPRECATION")
            val options = appWidgetManager.getAppWidgetOptions(appWidgetId)
            val sizes: List<SizeF> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                options.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
                    ?.takeIf { it.isNotEmpty() }
                    ?: listOf(SizeF(160f, 160f))
            } else {
                listOf(SizeF(160f, 160f))
            }

            // Build at most 1 view per distinct SizeF returned by launcher
            val map = linkedMapOf<SizeF, RemoteViews>()
            for (sz in sizes) {
                val tier = resolveTier(sz.width, sz.height)
                val frame = prepareSafeFrame(liveBitmap ?: fallbackThumb, tier)
                map[sz] = buildSingleTier(
                    context = context,
                    appWidgetId = appWidgetId,
                    tier = tier,
                    did = boundDid,
                    titleName = titleName,
                    shortName = shortName,
                    statusText = statusText,
                    dotRes = dotRes,
                    eventHint = eventHint,
                    isLiveFeedActive = isLiveFeedActive,
                    frameBitmap = frame
                )
            }
            return RemoteViews(map)
        }

        val opts = appWidgetManager.getAppWidgetOptions(appWidgetId)
        val minW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 160).toFloat()
        val minH = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 160).toFloat()
        val tier = resolveTier(minW, minH)
        return buildSingleTier(
            context = context,
            appWidgetId = appWidgetId,
            tier = tier,
            did = boundDid,
            titleName = titleName,
            shortName = shortName,
            statusText = statusText,
            dotRes = dotRes,
            eventHint = eventHint,
            isLiveFeedActive = isLiveFeedActive,
            frameBitmap = prepareSafeFrame(liveBitmap ?: fallbackThumb, tier)
        )
    }

    private fun buildSingleTier(
        context: Context,
        appWidgetId: Int,
        tier: WidgetTier,
        did: String,
        titleName: String,
        shortName: String,
        statusText: String,
        dotRes: Int,
        eventHint: String?,
        @Suppress("UNUSED_PARAMETER") isLiveFeedActive: Boolean,
        frameBitmap: Bitmap?
    ): RemoteViews {
        val views = RemoteViews(context.packageName, tier.layoutRes)
        val pipIntent = buildQuickPipPendingIntent(context, did)
        val openIntent = buildOpenControlPendingIntent(context, did)

        when (tier) {
            WidgetTier.TIER_1X1 -> {
                views.setTextViewText(R.id.widget_title, shortName)
                views.setImageViewResource(R.id.widget_status_dot, dotRes)
                views.setOnClickPendingIntent(R.id.widget_root, pipIntent)
            }
            WidgetTier.TIER_2X1 -> {
                views.setTextViewText(R.id.widget_title, titleName)
                views.setTextViewText(R.id.widget_status, statusText)
                views.setImageViewResource(R.id.widget_status_dot, dotRes)
                if (frameBitmap != null) {
                    views.setImageViewBitmap(R.id.widget_snapshot, frameBitmap)
                } else {
                    views.setImageViewResource(R.id.widget_snapshot, R.drawable.ic_widget_cam)
                }
                views.setOnClickPendingIntent(R.id.widget_body, pipIntent)
                views.setOnClickPendingIntent(R.id.widget_title_area, openIntent)
                views.setOnClickPendingIntent(R.id.widget_btn_pip, pipIntent)
            }
            WidgetTier.TIER_2X2 -> {
                views.setTextViewText(R.id.widget_title, titleName)
                views.setTextViewText(R.id.widget_status, statusText)
                views.setImageViewResource(R.id.widget_status_dot, dotRes)
                if (frameBitmap != null) {
                    views.setImageViewBitmap(R.id.widget_snapshot, frameBitmap)
                }
                views.setOnClickPendingIntent(R.id.widget_snapshot, pipIntent)
                views.setOnClickPendingIntent(R.id.widget_title_area, openIntent)
                views.setOnClickPendingIntent(R.id.widget_btn_pip, pipIntent)
            }
            WidgetTier.TIER_4X2 -> {
                views.setTextViewText(R.id.widget_title, titleName)
                views.setTextViewText(R.id.widget_status, statusText)
                views.setImageViewResource(R.id.widget_status_dot, dotRes)
                if (frameBitmap != null) {
                    views.setImageViewBitmap(R.id.widget_snapshot, frameBitmap)
                }
                views.setTextViewText(
                    R.id.widget_event_hint,
                    eventHint ?: "Tap feed or PiP for floating 360p"
                )
                views.setOnClickPendingIntent(R.id.widget_snapshot, pipIntent)
                views.setOnClickPendingIntent(R.id.widget_title_area, openIntent)
                views.setOnClickPendingIntent(R.id.widget_btn_open, openIntent)
                views.setOnClickPendingIntent(R.id.widget_btn_pip, pipIntent)
            }
        }
        return views
    }

    private fun resolveStatusText(
        context: Context,
        @Suppress("UNUSED_PARAMETER") isLive: Boolean,
        @Suppress("UNUSED_PARAMETER") liveFps: Float,
        eventHint: String?
    ): String {
        val app = context.applicationContext as? MiCamApp
        val softApReady = app?.networkMonitor?.status?.value?.softApInetAddress != null
        if (!softApReady && app != null) return "Hotspot off"
        if (!eventHint.isNullOrBlank()) return eventHint
        return "PiP · 360p"
    }

    private fun resolveDotRes(statusText: String, isLive: Boolean): Int = when {
        isLive -> R.drawable.widget_dot_live
        statusText.contains("Person", ignoreCase = true) ||
            statusText.contains("Motion", ignoreCase = true) -> R.drawable.widget_dot_warn
        statusText.contains("Hotspot off", ignoreCase = true) ||
            statusText.contains("Offline", ignoreCase = true) -> R.drawable.widget_dot_off
        else -> R.drawable.widget_dot_live
    }

    private fun buildQuickPipPendingIntent(context: Context, did: String): PendingIntent {
        val intent = Intent(context, QuickPipActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MiCamApp.EXTRA_CAMERA_DID, did)
            putExtra(MiCamApp.EXTRA_SOURCE, "widget_pip")
        }
        val requestCode = ("pip:$did").hashCode() and 0x7FFFFFFF
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildOpenControlPendingIntent(context: Context, did: String): PendingIntent {
        val intent = MiCamApp.createOpenControlIntent(context, did, source = "widget_open")
        val requestCode = ("open:$did").hashCode() and 0x7FFFFFFF
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun loadRgb565Snapshot(path: String, reqW: Int, reqH: Int): Bitmap? {
        val file = File(path)
        if (!file.exists()) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            var sample = 1
            while (bounds.outWidth / sample > reqW * 2 || bounds.outHeight / sample > reqH * 2) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.RGB_565
                inSampleSize = sample
            }
            BitmapFactory.decodeFile(path, opts)
        }.getOrNull()
    }

    private fun prepareSafeFrame(src: Bitmap?, tier: WidgetTier): Bitmap? {
        if (src == null || src.isRecycled || tier.maxThumbW <= 0) return null
        val targetW = tier.maxThumbW
        val targetH = tier.maxThumbH
        val scaled = if (src.width > targetW || src.height > targetH) {
            val ratio = minOf(targetW.toFloat() / src.width, targetH.toFloat() / src.height)
            val w = (src.width * ratio).toInt().coerceAtLeast(1)
            val h = (src.height * ratio).toInt().coerceAtLeast(1)
            runCatching { Bitmap.createScaledBitmap(src, w, h, true) }.getOrNull() ?: src
        } else {
            src
        }
        val rgb565 = if (scaled.config == Bitmap.Config.RGB_565) {
            scaled
        } else {
            runCatching { scaled.copy(Bitmap.Config.RGB_565, false) }.getOrNull() ?: scaled
        }
        return if (rgb565.byteCount <= MAX_PARCEL_BITMAP_BYTES) rgb565 else null
    }
}
