package com.opentalk.android.bubble.anim

/**
 * The entrance of the recording capsule (PLAN 7.2): hold [HOLD_MS] as the circle, expand over [EXPAND_MS] on HOUSE, reveal
 * the waveform at [WAVEFORM_AT_MS] fading in over [WAVEFORM_FADE_MS]; the reverse shrink takes [SHRINK_MS]. All offsets
 * are relative to the instant the recording starts. Pure.
 */
object EntranceTimeline {
    const val HOLD_MS = 260.0
    const val EXPAND_MS = 300.0
    const val WAVEFORM_AT_MS = 660.0
    const val WAVEFORM_FADE_MS = 200.0
    const val SHRINK_MS = 300.0

    /** The glow's fade in / out. */
    const val CHROME_MS = 220.0

    /** The app-icon cross-fade. */
    const val ICON_SWAP_MS = 180.0

    /** When the capsule has finished expanding. */
    const val EXPAND_END_MS = HOLD_MS + EXPAND_MS

    /** When the whole entrance is over. */
    const val END_MS = WAVEFORM_AT_MS + WAVEFORM_FADE_MS

    /** Capsule progress 0..1 [sinceStart] ms after the recording started (0 during the hold). */
    fun capsule(sinceStart: Double): Float {
        if (sinceStart <= HOLD_MS) return 0f
        return Easing.HOUSE.ease(((sinceStart - HOLD_MS) / EXPAND_MS).coerceIn(0.0, 1.0).toFloat())
    }

    /** Waveform opacity 0..1 [sinceStart] ms after the recording started (0 before [WAVEFORM_AT_MS]). */
    fun waveform(sinceStart: Double): Float {
        if (sinceStart <= WAVEFORM_AT_MS) return 0f
        return Easing.TW_EASE_OUT.ease(((sinceStart - WAVEFORM_AT_MS) / WAVEFORM_FADE_MS).coerceIn(0.0, 1.0).toFloat())
    }

    /** Capsule progress of the shrink [sinceStart] ms after it started (1 at the start, 0 at the end). */
    fun shrink(sinceStart: Double): Float = 1f - Easing.HOUSE.ease((sinceStart / SHRINK_MS).coerceIn(0.0, 1.0).toFloat())
}
