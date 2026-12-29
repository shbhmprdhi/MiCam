package com.example.feature.widgets

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.MiCamApp
import com.example.core.data.datastore.FastBootCache
import com.example.ui.theme.MiCamTheme
import com.example.ui.theme.MiCamThemeTokens
import com.example.ui.theme.SansFontFamily

/**
 * Minimal per-widget camera picker configuration activity.
 */
class MiCamWidgetConfigActivity : ComponentActivity() {

    private var appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(Activity.RESULT_CANCELED)

        appWidgetId = intent?.extras?.getInt(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID

        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }

        val app = application as MiCamApp
        val snap = app.fastBootCache.readFast()
        val cams = snap.cameras.ifEmpty {
            listOf(
                com.example.core.data.datastore.FastBootCamera("groundfloor", "groundfloor", "Ground Floor"),
                com.example.core.data.datastore.FastBootCamera("mainfloor", "mainfloor", "Main Floor")
            )
        }

        setContent {
            MiCamTheme(darkTheme = snap.darkTheme) {
                WidgetPickerContent(
                    cameras = cams,
                    onPick = { did, name ->
                        WidgetPrefs.bindWidget(this, appWidgetId, did, name)
                        val mgr = AppWidgetManager.getInstance(this)
                        val views = MiCamWidgetRenderer.buildResponsiveRemoteViews(
                            context = this,
                            appWidgetId = appWidgetId,
                            appWidgetManager = mgr,
                            isLiveFeedActive = false
                        )
                        mgr.updateAppWidget(appWidgetId, views)
                        setResult(
                            Activity.RESULT_OK,
                            Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                        )
                        finish()
                    },
                    onCancel = { finish() }
                )
            }
        }
    }
}

@Composable
private fun WidgetPickerContent(
    cameras: List<com.example.core.data.datastore.FastBootCamera>,
    onPick: (did: String, name: String) -> Unit,
    onCancel: () -> Unit
) {
    val colors = MiCamThemeTokens.colors
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas)
            .safeDrawingPadding()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "Choose Camera for Widget",
            color = colors.textPrimary,
            fontFamily = SansFontFamily,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Resize anytime from 1×1 PiP shortcut up to a full 4×3+ inline live card.",
            color = colors.textSecondary,
            fontFamily = SansFontFamily,
            fontSize = 13.sp
        )
        cameras.forEach { cam ->
            val did = cam.did.ifBlank { cam.id }
            val title = FastBootCache.toWidgetTitleCase(cam.displayName)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surface)
                    .border(1.dp, colors.hairline, RoundedCornerShape(16.dp))
                    .clickable { onPick(did, title) }
                    .padding(horizontal = 16.dp, vertical = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = title,
                        color = colors.textPrimary,
                        fontFamily = SansFontFamily,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "360p inline feed · Emerald PiP",
                        color = colors.textSecondary,
                        fontFamily = SansFontFamily,
                        fontSize = 12.sp
                    )
                }
                Text(
                    text = "Select",
                    color = colors.emerald,
                    fontFamily = SansFontFamily,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
        TextButton(onClick = onCancel) {
            Text("Cancel", color = colors.textSecondary)
        }
    }
}
