package com.opentalk.android.bubble

import com.opentalk.android.bubble.anim.GlowMath

/**
 * Design tokens of PLAN 7.2 as ARGB ints (no framework types, so the palette is JVM-testable). Theme follows
 * `cfg.theme` (`auto` = the system night mode).
 */
class BubbleTheme private constructor(
    val dark: Boolean,
    val fg: Int,
    val mutedFg: Int,
    /** Glass frost fill (white@0.56 / #0E0F13@0.69). */
    val frost: Int,
    /** Glass border (#1E212D@0.12 / white@0.08). */
    val border: Int,
    val error: Int,
    val haloOpacity: Float,
    val cometOpacity: Float,
    /** Drop-shadow colour (alpha included). */
    val shadow: Int,
    /** Opaque surface of the quick menu. */
    val menuSurface: Int,
) {
    companion object {
        val LIGHT = BubbleTheme(
            dark = false,
            fg = 0xFF171717.toInt(),
            mutedFg = 0xFF525252.toInt(),
            frost = GlowMath.withAlpha(0xFFFFFFFF.toInt(), 0.56f),
            border = GlowMath.withAlpha(0xFF1E212D.toInt(), 0.12f),
            error = 0xFFDC2626.toInt(),
            haloOpacity = 0.7f,
            cometOpacity = 0.85f,
            shadow = GlowMath.withAlpha(0xFF000000.toInt(), 0.18f),
            menuSurface = 0xFFFFFFFF.toInt(),
        )
        val DARK = BubbleTheme(
            dark = true,
            fg = 0xFFE8E8E8.toInt(),
            mutedFg = 0xFF8F8F8F.toInt(),
            frost = GlowMath.withAlpha(0xFF0E0F13.toInt(), 0.69f),
            border = GlowMath.withAlpha(0xFFFFFFFF.toInt(), 0.08f),
            error = 0xFFF87171.toInt(),
            haloOpacity = 0.8f,
            cometOpacity = 0.95f,
            shadow = GlowMath.withAlpha(0xFF000000.toInt(), 0.35f),
            menuSurface = 0xFF292B30.toInt(),
        )

        fun of(dark: Boolean): BubbleTheme = if (dark) DARK else LIGHT

        /** `cfg.theme` is `auto | light | dark`; [systemDark] is the current `Configuration.uiMode` night flag. */
        fun resolve(theme: String, systemDark: Boolean): BubbleTheme = when (theme) {
            "dark" -> DARK
            "light" -> LIGHT
            else -> of(systemDark)
        }
    }
}
