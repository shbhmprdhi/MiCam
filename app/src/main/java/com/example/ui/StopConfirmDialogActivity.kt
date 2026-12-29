package com.example.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.core.background.BackgroundActivityCoordinator
import com.example.ui.theme.MiCamTheme
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.PlusJakartaSansFontFamily

/**
 * Tiny translucent dialog Activity (excluded from Recents) launched by the silent
 * background notification's **STOP** button.
 *
 * Skips confirmation if nothing critical (Telegram upload / Surveillance Watch) is active.
 */
class StopConfirmDialogActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val snapshot = BackgroundActivityCoordinator.activeSnapshot()
        if (!BackgroundActivityCoordinator.hasCriticalActive()) {
            BackgroundActivityCoordinator.stopAllAndCleanup(this)
            finishAndRemoveTask()
            return
        }

        setFinishOnTouchOutside(true)
        setContent {
            MiCamTheme(darkTheme = isSystemInDarkTheme()) {
                val colors = MaterialTheme.colorScheme
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = colors.surfaceContainerHigh,
                    tonalElevation = 6.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "Stop active background tasks?",
                            fontFamily = PlusJakartaSansFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 17.sp,
                            color = colors.onSurface
                        )
                        Text(
                            text = "This stops active services, cleans incomplete .part files (preserving uploaded records), closes camera sockets, and exits MiCam.",
                            fontFamily = PlusJakartaSansFontFamily,
                            fontWeight = FontWeight.Normal,
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            color = colors.onSurfaceVariant
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(colors.surfaceContainerLowest, RoundedCornerShape(12.dp))
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            snapshot.forEach { (mod, detail) ->
                                val line = if (detail.isNotBlank()) "• ${mod.label} — $detail" else "• ${mod.label}"
                                Text(
                                    text = line,
                                    fontFamily = MonoFontFamily,
                                    fontSize = 11.sp,
                                    color = colors.onSurface
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            OutlinedButton(
                                onClick = { finish() },
                                modifier = Modifier.padding(end = 8.dp)
                            ) {
                                Text("Cancel", fontFamily = PlusJakartaSansFontFamily, fontWeight = FontWeight.Medium)
                            }
                            Button(
                                onClick = {
                                    BackgroundActivityCoordinator.stopAllAndCleanup(this@StopConfirmDialogActivity)
                                    finishAndRemoveTask()
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colors.error,
                                    contentColor = colors.onError
                                )
                            ) {
                                Text("Stop All & Exit", fontFamily = PlusJakartaSansFontFamily, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }
    }
}
