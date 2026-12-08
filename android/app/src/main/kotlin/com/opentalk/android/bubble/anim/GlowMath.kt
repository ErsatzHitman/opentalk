package com.opentalk.android.bubble.anim

import kotlin.math.floor

/**
 * Pure maths of the thinking glow and the preparing pulse (port of `pill/anim.rs` 241-300 and `glow.rs` gradients).
 * Colours are ARGB ints so the tests need no framework.
 */
object GlowMath {
    const val SPIN_MS = 1600.0
    const val BREATHE_MS = 1900.0
    const val PULSE_MS = 2000.0

    /** Logical radius of the halo/comet box on the 40x40 circle (inset -4). */
    const val GLOW_RADIUS = 24f
    const val RING_THICKNESS = 2.5f
    const val RING_OUTSET = 2f

    const val BRIGHT = 0xFF38BDF8.toInt()
    const val CORE = 0xFF2563EB.toInt()
    const val DEEP = 0xFF6366F1.toInt()
    const val HEAD = 0xFFEAF6FF.toInt()

    /** Tailwind `animate-pulse`: opacity 1 -> 0.5 -> 1 over 2 s. */
    fun pulseOpacity(elapsedMs: Double): Float {
        val phase = (mod(elapsedMs, PULSE_MS) / PULSE_MS).toFloat()
        return if (phase < 0.5f) {
            1f - 0.5f * Easing.PULSE.ease(phase * 2f)
        } else {
            0.5f + 0.5f * Easing.PULSE.ease((phase - 0.5f) * 2f)
        }
    }

    /** Orbit angle in degrees, 0 = top, clockwise. */
    fun angleDeg(elapsedMs: Double): Float = (mod(elapsedMs, SPIN_MS) / SPIN_MS * 360.0).toFloat()

    /** Rotation to apply to an Android `SweepGradient` (which starts at 3 o'clock) so its start sits at [angleDeg] from the top. */
    fun sweepRotationDeg(elapsedMs: Double): Float = angleDeg(elapsedMs) - 90f

    private fun breatheEase(elapsedMs: Double): Float {
        val phase = (mod(elapsedMs, BREATHE_MS) / BREATHE_MS).toFloat()
        return if (phase < 0.5f) Easing.EASE_IN_OUT.ease(phase * 2f) else 1f - Easing.EASE_IN_OUT.ease((phase - 0.5f) * 2f)
    }

    /** Halo opacity factor 0.55..1. */
    fun breatheOpacity(elapsedMs: Double): Float = 0.55f + 0.45f * breatheEase(elapsedMs)

    /** Halo scale 0.96..1.05. */
    fun breatheScale(elapsedMs: Double): Float = 0.96f + 0.09f * breatheEase(elapsedMs)

    /** Positions of the ring's conic gradient stops (core@25 %, deep@55 % at 45 %, core 75 %, bright 94 %, head 100 %). */
    val RING_POSITIONS = floatArrayOf(0f, 0.45f, 0.75f, 0.94f, 1f)

    /** The ring's colours (straight ARGB, already carrying the stop alphas). */
    val RING_COLORS = intArrayOf(withAlpha(CORE, 0.25f), withAlpha(DEEP, 0.55f), CORE, BRIGHT, HEAD)

    /** Comet conic gradient: transparent 0-55 %, core@70 % at 82 %, bright at 100 %. */
    val COMET_POSITIONS = floatArrayOf(0f, 0.55f, 0.82f, 1f)
    val COMET_COLORS = intArrayOf(0x00000000, 0x00000000, withAlpha(CORE, 0.7f), BRIGHT)

    /** Halo radial gradient over `r / closest-side`: core@90 % to 45 %, deep@70 % at 75 %, transparent at 100 %. */
    val HALO_POSITIONS = floatArrayOf(0f, 0.45f, 0.75f, 1f)
    val HALO_COLORS = intArrayOf(withAlpha(CORE, 0.9f), withAlpha(CORE, 0.9f), withAlpha(DEEP, 0.7f), withAlpha(DEEP, 0f))

    /** [argb] with its alpha multiplied by [a]. */
    fun withAlpha(argb: Int, a: Float): Int {
        val alpha = ((argb ushr 24) * a.coerceIn(0f, 1f) + 0.5f).toInt().coerceIn(0, 255)
        return (alpha shl 24) or (argb and 0x00FFFFFF)
    }

    private fun mod(v: Double, m: Double): Double = v - floor(v / m) * m
}
