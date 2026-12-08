package com.opentalk.android.bubble.anim

import kotlin.math.cos

/**
 * The waveform as OpenWhispr's `PillWaveform` draws it (pure port of `pill/anim.rs` 331-527): every [STEP_MS] the live
 * level is sampled, the bars shift one place to the left and the sample enters on the right; each bar then eases to its
 * new height over [EASE_MS] (ease-out). While the recording is silent the bars show only a slow idle ripple that fades out
 * as a bar's speech level rises. [heights] is a pure function of the fed samples and `t` and writes into a caller-owned
 * array, so the per-frame path allocates nothing.
 */
class WaveformModel {
    private val from = FloatArray(BARS)
    private val to = FloatArray(BARS)
    private val scratch = FloatArray(BARS)
    private var sampledAt = Double.NEGATIVE_INFINITY
    private var lastT = Double.NEGATIVE_INFINITY
    private var startedAt = Double.NaN
    private var endedAt = Double.POSITIVE_INFINITY

    /** New recording at [now]: start from silence (never replay the previous wave); the idle ripple's clock starts here. */
    fun begin(now: Double) {
        from.fill(0f)
        to.fill(0f)
        sampledAt = Double.NEGATIVE_INFINITY
        lastT = Double.NEGATIVE_INFINITY
        endedAt = Double.POSITIVE_INFINITY
        startedAt = if (now.isFinite()) now else Double.NaN
    }

    /** The recording ended at [now]: the picture holds from here. */
    fun end(now: Double) {
        if (now.isFinite()) endedAt = minOf(endedAt, now)
    }

    /** Advance to [now] (ms); takes a sample of [level] (0..1, anything else counts as 0) when 80 ms have passed. */
    fun tick(now: Double, level: Float) {
        if (!now.isFinite() || now < lastT) return
        lastT = now
        if (startedAt.isNaN()) startedAt = now
        if (now - sampledAt < STEP_MS) return
        val v = if (level.isFinite()) level.coerceIn(0f, 1f) else 0f
        levelsAt(now, scratch)
        scratch.copyInto(from)
        to.copyInto(to, 0, 1, BARS)
        to[BARS - 1] = v
        // a late tick (slow cadence) does not owe the missed samples: the next one is 80 ms from now
        sampledAt = now
    }

    private fun levelsAt(t: Double, out: FloatArray) {
        val k = easeOut((t - sampledAt) / EASE_MS).toFloat()
        for (i in 0 until BARS) out[i] = from[i] + (to[i] - from[i]) * k
    }

    /** Bar heights in logical px at [t]: the speech levels plus the idle ripple. Frozen at the last tick. */
    fun heights(t: Double, out: FloatArray) {
        levelsAt(minOf(t, lastT), scratch)
        val since = minOf(t, endedAt) - startedAt
        for (i in 0 until BARS) {
            val l = if (scratch[i].isFinite()) scratch[i] else 0f
            val giveWay = 1f - (l / IDLE_GIVE_WAY).coerceIn(0f, 1f)
            out[i] = barHeight(l) + idlePx(i, since) * giveWay * giveWay
        }
    }

    /** The recording is live at [t] (the idle ripple keeps the bars moving even in silence). */
    fun isLive(t: Double): Boolean = !startedAt.isNaN() && t < endedAt

    companion object {
        const val BARS = 11
        const val MIN_PX = 4f
        const val MAX_PX = 22f

        /** A new sample enters every 80 ms and the bars scroll one place. */
        const val STEP_MS = 80.0

        /** How long a bar takes to reach a new height (`transition-[height] duration-75 ease-out`). */
        const val EASE_MS = 75.0
        const val IDLE_PERIOD_MS = 1600.0
        const val IDLE_PX = 2.6f
        const val IDLE_GIVE_WAY = 0.2f
        const val IDLE_FADE_MS = 400.0

        /** Resting silhouette of the logo-sized pill (the compact pill before the first sample). */
        val RESTING = floatArrayOf(6f, 12f, 5f, 9f, 7f, 22f, 18f, 5f, 20f, 12f, 17f)

        /** Bar height for a display level in 0..1: `4 + level * 18`. Non-finite input draws the minimum. */
        fun barHeight(level: Float): Float {
            val l = if (level.isFinite()) level.coerceIn(0f, 1f) else 0f
            return MIN_PX + l * (MAX_PX - MIN_PX)
        }

        /** Extra height (px) the idle ripple adds to bar [i] [sinceStart] ms after the recording's first sample. */
        fun idlePx(i: Int, sinceStart: Double): Float {
            if (!sinceStart.isFinite() || sinceStart <= 0.0) return 0f
            val c = (BARS - 1) / 2.0
            val d = kotlin.math.abs(i - c) / c // 0 at the centre, 1 at either end
            val phase = 2.0 * Math.PI * (sinceStart / IDLE_PERIOD_MS - d * 0.45)
            val breathe = 0.5 - 0.5 * cos(phase) // starts at 0, so the ripple grows out of the floor
            val taper = 1.0 - 0.4 * d
            val fade = minOf(sinceStart / IDLE_FADE_MS, 1.0)
            return (IDLE_PX * breathe * taper * fade).toFloat()
        }

        /** CSS `ease-out` (cubic-bezier(0, 0, 0.58, 1)) at progress [x] in 0..1. */
        fun easeOut(x: Double): Double {
            val xc = x.coerceIn(0.0, 1.0)
            var s = xc
            for (i in 0 until 6) {
                val d = 6.0 * (1 - s) * s * 0.58 - 3.0 * s * s * 0.58 + 3.0 * s * s
                if (kotlin.math.abs(d) < 1e-6) break
                val bx = 3.0 * (1 - s) * s * s * 0.58 + s * s * s
                s = (s - (bx - xc) / d).coerceIn(0.0, 1.0)
            }
            return 3.0 * (1 - s) * (1 - s) * s + 3.0 * (1 - s) * s * s + s * s * s
        }
    }
}
