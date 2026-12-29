package com.example.feature.widgets

import android.content.Context
import com.example.core.data.datastore.FastBootCache

/**
 * Strictly non-sensitive SharedPreferences store for per-widget camera bindings and live state.
 */
object WidgetPrefs {
    private const val PREFS = "micam_widgets_v1"
    private const val KEY_DID_PREFIX = "did_"
    private const val KEY_NAME_PREFIX = "name_"
    private const val KEY_EVENT_PREFIX = "evt_"
    private const val KEY_LIVE_SET = "live_widget_ids"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun bindWidget(context: Context, appWidgetId: Int, did: String, rawName: String) {
        val cleanName = FastBootCache.toWidgetTitleCase(rawName)
        prefs(context).edit()
            .putString("$KEY_DID_PREFIX$appWidgetId", did)
            .putString("$KEY_NAME_PREFIX$appWidgetId", cleanName)
            .apply()
    }

    fun getBoundDid(context: Context, appWidgetId: Int): String? =
        prefs(context).getString("$KEY_DID_PREFIX$appWidgetId", null)?.takeIf { it.isNotBlank() }

    fun getBoundName(context: Context, appWidgetId: Int): String {
        val saved = prefs(context).getString("$KEY_NAME_PREFIX$appWidgetId", null)
        return FastBootCache.toWidgetTitleCase(saved ?: "Ground Floor")
    }

    fun setLastEventHint(context: Context, did: String, hint: String) {
        prefs(context).edit().putString("$KEY_EVENT_PREFIX$did", hint).apply()
    }

    fun getLastEventHint(context: Context, did: String): String? =
        prefs(context).getString("$KEY_EVENT_PREFIX$did", null)?.takeIf { it.isNotBlank() }

    fun getLiveWidgetIds(context: Context): Set<Int> {
        val raw = prefs(context).getStringSet(KEY_LIVE_SET, emptySet()).orEmpty()
        return raw.mapNotNull { it.toIntOrNull() }.toSet()
    }

    fun setWidgetLive(context: Context, appWidgetId: Int, live: Boolean) {
        val current = prefs(context).getStringSet(KEY_LIVE_SET, emptySet()).orEmpty().toMutableSet()
        if (live) current.add(appWidgetId.toString()) else current.remove(appWidgetId.toString())
        prefs(context).edit().putStringSet(KEY_LIVE_SET, current).apply()
    }

    fun clearAllLive(context: Context) {
        prefs(context).edit().remove(KEY_LIVE_SET).apply()
    }

    fun removeWidget(context: Context, appWidgetId: Int) {
        val current = prefs(context).getStringSet(KEY_LIVE_SET, emptySet()).orEmpty().toMutableSet()
        current.remove(appWidgetId.toString())
        prefs(context).edit()
            .remove("$KEY_DID_PREFIX$appWidgetId")
            .remove("$KEY_NAME_PREFIX$appWidgetId")
            .putStringSet(KEY_LIVE_SET, current)
            .apply()
    }
}
