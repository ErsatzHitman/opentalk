package com.opentalk.android.bubble.anim

/**
 * A scalar with CSS-transition semantics (port of `pill/anim.rs` `Track`): retargeting starts a new transition from the
 * current value; segments may be scheduled in the future, and scheduling earlier than a pending segment drops it.
 * `value` never allocates.
 */
class Track(initial: Float) {
    private class Seg(val start: Double, val dur: Double, val from: Float, val to: Float, val ease: Bezier)

    private var init = initial
    private val segs = ArrayList<Seg>(2)

    fun value(t: Double): Float {
        var v = init
        for (i in segs.indices) {
            val s = segs[i]
            if (s.start > t) break
            v = if (s.dur <= 0.0) {
                s.to
            } else {
                val p = ((t - s.start) / s.dur).coerceIn(0.0, 1.0).toFloat()
                s.from + (s.to - s.from) * s.ease.ease(p)
            }
        }
        return v
    }

    /** Final value once every segment finished. */
    val target: Float get() = if (segs.isEmpty()) init else segs[segs.size - 1].to

    /** Time at which the last segment ends. */
    val endTime: Double get() = if (segs.isEmpty()) Double.NEGATIVE_INFINITY else segs[segs.size - 1].let { it.start + it.dur }

    fun isActive(t: Double): Boolean = t < endTime

    /** Start a transition at [start] toward [to]. */
    fun setAt(start: Double, to: Float, dur: Double, ease: Bezier) {
        val from = value(start)
        segs.removeAll { it.start >= start }
        if (segs.size > 1) {
            val keep = segs.size - 1
            init = value(segs[keep].start)
            segs.subList(0, keep).clear()
        }
        segs.add(Seg(start, dur, from, to, ease))
    }

    /** Jump straight to [v]. */
    fun snap(v: Float) {
        init = v
        segs.clear()
    }
}
