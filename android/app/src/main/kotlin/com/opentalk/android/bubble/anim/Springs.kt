package com.opentalk.android.bubble.anim

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/** A damped spring: `zeta` < 1 overshoots and bounces, 1 settles as fast as possible without one. */
data class SpringParams(val omega: Double, val zeta: Double)

/** Closed-form spring presets of PLAN 7.2 (port of `pill/anim.rs` 98-183). */
object Springs {
    /** The detached cancel button / toast popping out: about 8 % overshoot, peak near 230 ms, settled in 400 ms. */
    val CANCEL_POP = SpringParams(omega = 17.0, zeta = 0.62)

    /** ... and tucking back in: firm, no bounce. */
    val CANCEL_TUCK = SpringParams(omega = 28.0, zeta = 1.0)

    /** About how long [CANCEL_POP] takes to settle. */
    const val POP_SETTLE_MS = 400.0
}

/**
 * A value driven by a damped spring toward a target, in closed form (exact at any frame rate). A new target keeps the
 * current position and velocity, so reversing mid-flight is seamless. Pure: a function of the time argument.
 */
class Spring(initial: Float) {
    var target: Float = initial
        private set
    private var x0 = 0.0
    private var v0 = 0.0
    private var t0 = 0.0
    private var p = Springs.CANCEL_TUCK

    private var sx = 0.0
    private var sv = 0.0

    /** Offset from the target and velocity `t - t0` ms after the last retarget (written to [sx] / [sv]). */
    private fun eval(t: Double) {
        if (x0 == 0.0 && v0 == 0.0) {
            sx = 0.0
            sv = 0.0
            return
        }
        val dt = maxOf((t - t0) / 1000.0, 0.0)
        val w = p.omega
        val z = p.zeta
        if (z < 1.0) {
            val wd = w * sqrt(1.0 - z * z)
            val b = (v0 + z * w * x0) / wd
            val s = sin(wd * dt)
            val c = cos(wd * dt)
            val e = exp(-z * w * dt)
            sx = e * (x0 * c + b * s)
            sv = e * ((b * wd - z * w * x0) * c - (x0 * wd + z * w * b) * s)
        } else {
            val b = v0 + w * x0
            val e = exp(-w * dt)
            sx = e * (x0 + b * dt)
            sv = e * (b - w * (x0 + b * dt))
        }
    }

    /** Position at [t]; exactly the target once the spring has come to rest. */
    fun value(t: Double): Float {
        if (!isActive(t)) return target
        return (target + sx).toFloat()
    }

    /** Still visibly moving: more than 1/1000 away or faster than 0.01 per second. */
    fun isActive(t: Double): Boolean {
        eval(t)
        return abs(sx) > REST_X || abs(sv) > REST_V
    }

    /** Head for [to] from wherever the spring is at [now], with [params]. */
    fun set(now: Double, to: Float, params: SpringParams) {
        eval(now)
        val pos = target + sx
        val vel = sv
        target = to
        x0 = pos - to
        v0 = vel
        t0 = now
        p = params
    }

    fun snap(v: Float) {
        target = v
        x0 = 0.0
        v0 = 0.0
        t0 = 0.0
    }

    private companion object {
        const val REST_X = 1e-3
        const val REST_V = 1e-2
    }
}
