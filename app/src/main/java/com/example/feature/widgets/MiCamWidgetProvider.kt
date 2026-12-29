package com.example.feature.widgets

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle

/**
 * Zero-polling passive AppWidgetProvider for MiCam responsive home-screen widgets.
 * Supports `onUpdate`, `onAppWidgetOptionsChanged`, `onDeleted`, and Android's
 * native `requestPinAppWidget` helper.
 */
class MiCamWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (appWidgetId in appWidgetIds) {
            val views = MiCamWidgetRenderer.buildResponsiveRemoteViews(
                context = context,
                appWidgetId = appWidgetId,
                appWidgetManager = appWidgetManager,
                isLiveFeedActive = false
            )
            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        val views = MiCamWidgetRenderer.buildResponsiveRemoteViews(
            context = context,
            appWidgetId = appWidgetId,
            appWidgetManager = appWidgetManager,
            isLiveFeedActive = false
        )
        appWidgetManager.updateAppWidget(appWidgetId, views)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            WidgetPrefs.removeWidget(context, id)
        }
        if (WidgetPrefs.getLiveWidgetIds(context).isEmpty()) {
            WidgetLiveFeedService.stopIfRunning(context, reason = "widget_removed")
        }
    }

    override fun onDisabled(context: Context) {
        WidgetPrefs.clearAllLive(context)
        WidgetLiveFeedService.stopIfRunning(context, reason = "widget_removed")
    }

    companion object {
        fun refreshAllPassive(context: Context) {
            runCatching {
                val mgr = AppWidgetManager.getInstance(context)
                val component = ComponentName(context, MiCamWidgetProvider::class.java)
                val ids = mgr.getAppWidgetIds(component)
                if (ids.isEmpty()) return
                val liveIds = WidgetPrefs.getLiveWidgetIds(context)
                for (id in ids) {
                    if (id in liveIds) continue // active inline feed owns live frame pushes
                    val views = MiCamWidgetRenderer.buildResponsiveRemoteViews(
                        context = context,
                        appWidgetId = id,
                        appWidgetManager = mgr,
                        isLiveFeedActive = false
                    )
                    mgr.updateAppWidget(id, views)
                }
            }
        }

        fun notifyEventHint(context: Context, did: String, hint: String) {
            WidgetPrefs.setLastEventHint(context, did, hint)
            refreshAllPassive(context)
        }

        /**
         * Requests the launcher to pin a new MiCam widget on the user's home screen.
         * Returns true if the launcher accepted the pin request.
         */
        fun pinWidget(context: Context, cameraDid: String, cameraName: String): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
            val mgr = AppWidgetManager.getInstance(context)
            if (!mgr.isRequestPinAppWidgetSupported) return false
            val component = ComponentName(context, MiCamWidgetProvider::class.java)
            val bundle = Bundle().apply {
                putString(com.example.MiCamApp.EXTRA_CAMERA_DID, cameraDid)
                putString("extra_camera_name", cameraName)
            }
            return runCatching {
                mgr.requestPinAppWidget(component, bundle, null)
            }.getOrDefault(false)
        }
    }
}
