package com.opentalk.android.bubble

import kotlin.math.hypot

/** Pure geometry of snapping, clamping and the dismiss target (PLAN 7.4). All lengths are in px. */
object SnapMath {
    enum class Edge(val wire: String) {
        LEFT("left"),
        RIGHT("right"),
        ;

        companion object {
            /** The persisted `bubble.edge` value; anything unknown means [RIGHT] (the default). */
            fun fromWire(s: String?): Edge = if (s == LEFT.wire) LEFT else RIGHT
        }
    }

    /** Where a magnetised point ends up. */
    class Point(val x: Float, val y: Float)

    /** The horizontal screen edge nearest to a bubble centred at [centerX]. */
    fun nearestEdge(centerX: Float, screenW: Float): Edge = if (centerX < screenW / 2f) Edge.LEFT else Edge.RIGHT

    /** Left coordinate of a bubble [bubbleW] wide docked to [edge] with [marginPx] between it and the screen edge. */
    fun snappedX(edge: Edge, screenW: Float, bubbleW: Float, marginPx: Float): Float = when (edge) {
        Edge.LEFT -> marginPx
        Edge.RIGHT -> screenW - marginPx - bubbleW
    }

    /** Top coordinate of a bubble [h] tall kept between the insets. */
    fun clampY(y: Float, h: Float, insetTop: Float, insetBottom: Float, screenH: Float): Float {
        val lo = insetTop
        val hi = screenH - insetBottom - h
        return if (hi < lo) lo else y.coerceIn(lo, hi)
    }

    /** Vertical centre as a fraction of the usable height (screen height minus the insets), 0..1. */
    fun yToFraction(centerY: Float, insetTop: Float, insetBottom: Float, screenH: Float): Float {
        val usable = screenH - insetTop - insetBottom
        if (usable <= 0f) return 0.5f
        return ((centerY - insetTop) / usable).coerceIn(0f, 1f)
    }

    /** Top coordinate of a bubble [h] tall whose centre sits at [fraction] of the usable height, clamped on screen. */
    fun fractionToY(fraction: Float, h: Float, insetTop: Float, insetBottom: Float, screenH: Float): Float {
        val usable = screenH - insetTop - insetBottom
        val f = if (fraction.isFinite()) fraction.coerceIn(0f, 1f) else 0.5f
        return clampY(insetTop + f * usable - h / 2f, h, insetTop, insetBottom, screenH)
    }

    /** Whether a release at ([cx], [cy]) lands on the dismiss target. */
    fun dismissHit(cx: Float, cy: Float, targetCx: Float, targetCy: Float, radiusPx: Float): Boolean =
        hypot(cx - targetCx, cy - targetCy) <= radiusPx

    /**
     * Pulls ([cx], [cy]) toward the target inside [magnetRadius]: no pull at the rim, the exact target at the centre
     * (strength 1 - (d / r)^2), so the bubble sticks to the X without a jump.
     */
    fun magnet(cx: Float, cy: Float, targetCx: Float, targetCy: Float, magnetRadius: Float): Point {
        val d = hypot(cx - targetCx, cy - targetCy)
        if (d >= magnetRadius || magnetRadius <= 0f) return Point(cx, cy)
        val t = d / magnetRadius
        val strength = 1f - t * t
        return Point(cx + (targetCx - cx) * strength, cy + (targetCy - cy) * strength)
    }
}
