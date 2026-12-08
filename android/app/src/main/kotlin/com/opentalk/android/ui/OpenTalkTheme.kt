package com.opentalk.android.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Brand = Color(0xFF3D5AFE)
private val BrandDark = Color(0xFF1F2A6B)
private val Ink = Color(0xFF0E1116)

private val LightColors: ColorScheme = lightColorScheme(
    primary = Brand,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDDE1FF),
    onPrimaryContainer = BrandDark,
    secondary = Color(0xFF5A5D72),
    secondaryContainer = Color(0xFFE0E1F9),
    onSecondaryContainer = Color(0xFF171A2C),
    background = Color(0xFFFEFBFF),
    onBackground = Ink,
    surface = Color(0xFFFEFBFF),
    onSurface = Ink,
)

private val DarkColors: ColorScheme = darkColorScheme(
    primary = Color(0xFFB8C3FF),
    onPrimary = Color(0xFF00218F),
    primaryContainer = BrandDark,
    onPrimaryContainer = Color(0xFFDDE1FF),
    secondary = Color(0xFFC3C5DD),
    secondaryContainer = Color(0xFF424659),
    onSecondaryContainer = Color(0xFFE0E1F9),
    background = Ink,
    onBackground = Color(0xFFE4E1E6),
    surface = Ink,
    onSurface = Color(0xFFE4E1E6),
)

/** Whether the theme choice [mode] (`OtConfig.theme`: auto | light | dark) is dark given the system setting. */
fun isDarkTheme(mode: String, systemDark: Boolean): Boolean = when (mode) {
    "dark" -> true
    "light" -> false
    else -> systemDark
}

/** Material 3 theme; dynamic colour is off on purpose (brand parity); follows `OtConfig.theme`. */
@Composable
fun OpenTalkTheme(themeMode: String = "auto", content: @Composable () -> Unit) {
    val dark = isDarkTheme(themeMode, isSystemInDarkTheme())
    MaterialTheme(colorScheme = if (dark) DarkColors else LightColors, content = content)
}
