package com.example.ui.theme

import android.app.Activity
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

@Immutable
data class MiCamColors(
    val isDark: Boolean,
    val canvas: Color,
    val surface: Color,
    val surfaceSubtle: Color,
    val hairline: Color,
    val hairlineStrong: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val accentPrimary: Color,
    val onAccentPrimary: Color,
    val pillNavBg: Color,
    val emerald: Color,
    val emeraldContainer: Color,
    val amber: Color,
    val amberContainer: Color,
    val crimson: Color,
    val crimsonContainer: Color,
    val warmGold: Color
)

// Warm Ivory ("Latte") Light Palette — 100% UNTOUCHED
private val LightMiCamColors = MiCamColors(
    isDark = false,
    canvas = IvoryCanvas,
    surface = IvorySurface,
    surfaceSubtle = IvorySurfaceSubtle,
    hairline = IvoryHairline,
    hairlineStrong = IvoryHairlineStrong,
    textPrimary = InkPrimary,
    textSecondary = InkSecondary,
    textTertiary = InkTertiary,
    accentPrimary = ObsidianAccent,
    onAccentPrimary = IvorySurface,
    pillNavBg = PillNavLightBg,
    emerald = StatusEmerald,
    emeraldContainer = StatusEmeraldContainerLight,
    amber = StatusAmber,
    amberContainer = StatusAmberContainerLight,
    crimson = StatusCrimson,
    crimsonContainer = StatusCrimsonContainerLight,
    warmGold = WarmGoldAccent
)

// Pure AMOLED Dark Palette
private val DarkMiCamColors = MiCamColors(
    isDark = true,
    canvas = AmoledCanvas,
    surface = AmoledSurface,
    surfaceSubtle = AmoledSurfaceSubtle,
    hairline = AmoledHairline,
    hairlineStrong = AmoledHairlineStrong,
    textPrimary = DarkInkPrimary,
    textSecondary = DarkInkSecondary,
    textTertiary = DarkInkTertiary,
    accentPrimary = DarkInkPrimary,
    onAccentPrimary = Color(0xFF09090B),
    pillNavBg = PillNavDarkBg,
    emerald = StatusEmerald,
    emeraldContainer = StatusEmeraldContainerDark,
    amber = StatusAmber,
    amberContainer = StatusAmberContainerDark,
    crimson = StatusCrimson,
    crimsonContainer = StatusCrimsonContainerDark,
    warmGold = WarmGoldAccent
)

private val MiCamLightScheme = lightColorScheme(
    primary = ObsidianAccent,
    onPrimary = IvorySurface,
    secondary = WarmBlueAccent,
    onSecondary = Color.White,
    tertiary = WarmGoldAccent,
    background = IvoryCanvas,
    onBackground = InkPrimary,
    surface = IvorySurface,
    onSurface = InkPrimary,
    surfaceVariant = IvorySurfaceSubtle,
    onSurfaceVariant = InkSecondary,
    outline = IvoryHairline,
    outlineVariant = IvoryHairlineStrong,
    error = StatusCrimson,
    onError = Color.White
)

private val MiCamDarkScheme = darkColorScheme(
    primary = DarkInkPrimary,
    onPrimary = Color(0xFF09090B),
    secondary = WarmBlueAccent,
    onSecondary = Color.White,
    tertiary = WarmGoldAccent,
    background = AmoledCanvas,
    onBackground = DarkInkPrimary,
    surface = AmoledSurface,
    onSurface = DarkInkPrimary,
    surfaceVariant = AmoledSurfaceSubtle,
    onSurfaceVariant = DarkInkSecondary,
    outline = AmoledHairline,
    outlineVariant = AmoledHairlineStrong,
    error = StatusCrimson,
    onError = Color.White
)

val LocalMiCamColors = staticCompositionLocalOf { LightMiCamColors }

val MiCamShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

object MiCamThemeTokens {
    val colors: MiCamColors
        @Composable get() = LocalMiCamColors.current
}

@Composable
fun MiCamTheme(
    darkTheme: Boolean,
    content: @Composable () -> Unit
) {
    val tokens = if (darkTheme) DarkMiCamColors else LightMiCamColors
    val scheme = if (darkTheme) MiCamDarkScheme else MiCamLightScheme

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !darkTheme
            insetsController.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    CompositionLocalProvider(LocalMiCamColors provides tokens) {
        MaterialTheme(
            colorScheme = scheme,
            typography = AppTypography,
            shapes = MiCamShapes,
            content = content
        )
    }
}
