package ru.uzel.bridge.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/**
 * Основная палитра задаётся в design/tokens.json. Цвета из обоев включаются отдельно.
 */
private val LightColors = lightColorScheme(
    primary = Color(0xFF08795D), onPrimary = Color.White,
    primaryContainer = Color(0xFFDDF5EB), onPrimaryContainer = Color(0xFF052E23),
    secondary = Color(0xFF3E5950), onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCEAE4), onSecondaryContainer = Color(0xFF0F261F),
    tertiary = Color(0xFF94530A), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFEFD7), onTertiaryContainer = Color(0xFF451A03),
    error = Color(0xFFB52F44), onError = Color.White,
    errorContainer = Color(0xFFFFE4E6), onErrorContainer = Color(0xFF4C0519),
    background = Color(0xFFF8FAF9), onBackground = Color(0xFF152923),
    surface = Color(0xFFF8FAF9), onSurface = Color(0xFF152923),
    surfaceVariant = Color(0xFFE2EAE6), onSurfaceVariant = Color(0xFF526862),
    outline = Color(0xFF7A8B84), outlineVariant = Color(0xFFDFE9E4),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF7F9F8),
    surfaceContainer = Color.White, surfaceContainerHigh = Color(0xFFF3F6F4),
    surfaceContainerHighest = Color(0xFFEDF2F0),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF2DD4A8), onPrimary = Color(0xFF05221A),
    primaryContainer = Color(0xFF0E3B2F), onPrimaryContainer = Color(0xFFA7F3DC),
    secondary = Color(0xFF94B8AC), onSecondary = Color(0xFF0F2921),
    secondaryContainer = Color(0xFF1E312B), onSecondaryContainer = Color(0xFFD1E8DF),
    tertiary = Color(0xFFFFC674), onTertiary = Color(0xFF3B2100),
    tertiaryContainer = Color(0xFF3D2A0B), onTertiaryContainer = Color(0xFFFDE68A),
    error = Color(0xFFFF8294), onError = Color(0xFF4C0519),
    errorContainer = Color(0xFF4C1120), onErrorContainer = Color(0xFFFFE4E6),
    background = Color(0xFF0B0E0D), onBackground = Color(0xFFE7EFEC),
    surface = Color(0xFF0B0E0D), onSurface = Color(0xFFE7EFEC),
    surfaceVariant = Color(0xFF202A27), onSurfaceVariant = Color(0xFFA1B3AC),
    outline = Color(0xFF5A6B64), outlineVariant = Color(0xFF34433E),
    surfaceContainerLowest = Color(0xFF070A09), surfaceContainerLow = Color(0xFF101514),
    surfaceContainer = Color(0xFF121716), surfaceContainerHigh = Color(0xFF171E1C),
    surfaceContainerHighest = Color(0xFF202927),
)

@Composable
fun isDark(themeMode: Int): Boolean = when (themeMode) {
    1 -> false
    2 -> true
    else -> isSystemInDarkTheme()
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun UzelTheme(themeMode: Int, dynamicColor: Boolean, content: @Composable () -> Unit) {
    val dark = isDark(themeMode)
    val ctx = LocalContext.current
    val scheme: ColorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> DarkColors
        else -> LightColors
    }
    MaterialExpressiveTheme(
        colorScheme = scheme,
        motionScheme = MotionScheme.expressive(),
        content = content,
    )
}
