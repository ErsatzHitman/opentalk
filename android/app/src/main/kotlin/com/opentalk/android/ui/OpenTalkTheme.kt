package com.opentalk.android.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

// Fallback palette (Android 10/11, where Material You dynamic colour does not exist): a Material 3 tonal palette
// generated from the brand indigo #3D5AFE.
private val LightColors: ColorScheme = lightColorScheme(
    primary = Color(0xFF4355B9),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDEE0FF),
    onPrimaryContainer = Color(0xFF00105C),
    secondary = Color(0xFF5B5D72),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE0E1F9),
    onSecondaryContainer = Color(0xFF181A2C),
    tertiary = Color(0xFF77536D),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFD7F1),
    onTertiaryContainer = Color(0xFF2D1228),
    error = Color(0xFFBA1A1A),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Color(0xFFFBF8FF),
    onBackground = Color(0xFF1B1B21),
    surface = Color(0xFFFBF8FF),
    onSurface = Color(0xFF1B1B21),
    surfaceVariant = Color(0xFFE3E1EC),
    onSurfaceVariant = Color(0xFF46464F),
    outline = Color(0xFF767680),
    outlineVariant = Color(0xFFC7C5D0),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF5F2FA),
    surfaceContainer = Color(0xFFEFEDF4),
    surfaceContainerHigh = Color(0xFFE9E7EF),
    surfaceContainerHighest = Color(0xFFE4E1E9),
)

private val DarkColors: ColorScheme = darkColorScheme(
    primary = Color(0xFFBAC3FF),
    onPrimary = Color(0xFF08218A),
    primaryContainer = Color(0xFF293CA0),
    onPrimaryContainer = Color(0xFFDEE0FF),
    secondary = Color(0xFFC4C5DD),
    onSecondary = Color(0xFF2D2F42),
    secondaryContainer = Color(0xFF434659),
    onSecondaryContainer = Color(0xFFE0E1F9),
    tertiary = Color(0xFFE6BAD7),
    onTertiary = Color(0xFF44263D),
    tertiaryContainer = Color(0xFF5D3C55),
    onTertiaryContainer = Color(0xFFFFD7F1),
    error = Color(0xFFFFB4AB),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF131318),
    onBackground = Color(0xFFE4E1E9),
    surface = Color(0xFF131318),
    onSurface = Color(0xFFE4E1E9),
    surfaceVariant = Color(0xFF46464F),
    onSurfaceVariant = Color(0xFFC7C5D0),
    outline = Color(0xFF90909A),
    outlineVariant = Color(0xFF46464F),
    surfaceContainerLowest = Color(0xFF0E0E13),
    surfaceContainerLow = Color(0xFF1B1B21),
    surfaceContainer = Color(0xFF1F1F25),
    surfaceContainerHigh = Color(0xFF2A292F),
    surfaceContainerHighest = Color(0xFF34343A),
)

private val OpenTalkShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

/** Whether the theme choice [mode] (`OtConfig.theme`: auto | light | dark) is dark given the system setting. */
fun isDarkTheme(mode: String, systemDark: Boolean): Boolean = when (mode) {
    "dark" -> true
    "light" -> false
    else -> systemDark
}

/**
 * Material 3 theme. On Android 12+ the colours follow the wallpaper (Material You) like the system apps; older phones
 * get the brand palette. Light or dark follows `OtConfig.theme`.
 */
@Composable
fun OpenTalkTheme(themeMode: String = "auto", content: @Composable () -> Unit) {
    val dark = isDarkTheme(themeMode, isSystemInDarkTheme())
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            withTonalContainers(if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context), context, dark)
        dark -> DarkColors
        else -> LightColors
    }
    MaterialTheme(colorScheme = colors, shapes = OpenTalkShapes, content = content)
}

/**
 * Container roles from the wallpaper's tonal palettes at the Material 3 tones (light: 100 on 900, dark: 700 on 100).
 * Some Android 14+ builds hand Compose mid-tone containers (about tone 50, white text), which turns chips and cards
 * into grey slabs; the `system_accent*` palettes exist since Android 12 and are the same on every phone.
 */
@androidx.annotation.RequiresApi(Build.VERSION_CODES.S)
private fun withTonalContainers(base: androidx.compose.material3.ColorScheme, context: android.content.Context, dark: Boolean): androidx.compose.material3.ColorScheme {
    fun c(id: Int) = Color(context.getColor(id))
    return if (dark) {
        base.copy(
            primaryContainer = c(android.R.color.system_accent1_700), onPrimaryContainer = c(android.R.color.system_accent1_100),
            secondaryContainer = c(android.R.color.system_accent2_700), onSecondaryContainer = c(android.R.color.system_accent2_100),
            tertiaryContainer = c(android.R.color.system_accent3_700), onTertiaryContainer = c(android.R.color.system_accent3_100),
        )
    } else {
        base.copy(
            primaryContainer = c(android.R.color.system_accent1_100), onPrimaryContainer = c(android.R.color.system_accent1_900),
            secondaryContainer = c(android.R.color.system_accent2_100), onSecondaryContainer = c(android.R.color.system_accent2_900),
            tertiaryContainer = c(android.R.color.system_accent3_100), onTertiaryContainer = c(android.R.color.system_accent3_900),
        )
    }
}
