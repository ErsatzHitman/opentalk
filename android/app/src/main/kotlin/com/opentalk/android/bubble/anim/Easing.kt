package com.opentalk.android.bubble.anim

import android.view.animation.Interpolator
import android.view.animation.PathInterpolator

/**
 * CSS `cubic-bezier(x1, y1, x2, y2)` as pure math (port of `pill/anim.rs` `Bezier`). The JVM tests exercise this class;
 * [Easing.interpolator] wraps the same curve in an Android `PathInterpolator` for `ValueAnimator` / `SpringAnimation`
 * users (nothing in the per-frame renderer allocates one).
 */
class Bezier(val x1: Float, val y1: Float, val x2: Float, val y2: Float) {
    private val identity = x1 == y1 && x2 == y2

    /** Progress `x` in 0..1 to the eased value (Newton, bisection fallback). */
    fun ease(x: Float): Float {
        if (x <= 0f) return 0f
        if (x >= 1f) return 1f
        if (identity) return x
        var t = x
        for (i in 0 until NEWTON_STEPS) {
            val err = sample(x1, x2, t) - x
            if (abs(err) < EPS) return sample(y1, y2, t)
            val d = slope(x1, x2, t)
            if (abs(d) < EPS) break
            t -= err / d
        }
        var lo = 0f
        var hi = 1f
        t = x
        for (i in 0 until BISECT_STEPS) {
            val v = sample(x1, x2, t)
            if (abs(v - x) < EPS) break
            if (v < x) lo = t else hi = t
            t = (lo + hi) * 0.5f
        }
        return sample(y1, y2, t)
    }

    private fun abs(v: Float) = if (v < 0f) -v else v

    private companion object {
        const val EPS = 1e-6f
        const val NEWTON_STEPS = 6
        const val BISECT_STEPS = 24

        /** 3(1-t)^2 t a + 3(1-t) t^2 b + t^3 */
        fun sample(a: Float, b: Float, t: Float): Float {
            val it = 1f - t
            return 3f * it * it * t * a + 3f * it * t * t * b + t * t * t
        }

        fun slope(a: Float, b: Float, t: Float): Float {
            val it = 1f - t
            return 3f * it * it * a + 6f * it * t * (b - a) + 3f * t * t * (1f - b)
        }
    }
}

/** The curves of PLAN 7.2 (HOUSE etc.). */
object Easing {
    /** The house motion curve `cubic-bezier(0.2, 0, 0, 1)`. */
    val HOUSE = Bezier(0.2f, 0f, 0f, 1f)

    /** CSS keyword `ease-out`. */
    val CSS_EASE_OUT = Bezier(0f, 0f, 0.58f, 1f)

    /** Tailwind `ease-out`. */
    val TW_EASE_OUT = Bezier(0f, 0f, 0.2f, 1f)

    /** CSS keyword `ease-in-out` (signal breathe). */
    val EASE_IN_OUT = Bezier(0.42f, 0f, 0.58f, 1f)

    /** Tailwind `animate-pulse` timing function. */
    val PULSE = Bezier(0.4f, 0f, 0.6f, 1f)

    val LINEAR = Bezier(0f, 0f, 1f, 1f)

    /** The Android twin of [b] (for `ValueAnimator.setInterpolator`). */
    fun interpolator(b: Bezier): Interpolator = PathInterpolator(b.x1, b.y1, b.x2, b.y2)
}
