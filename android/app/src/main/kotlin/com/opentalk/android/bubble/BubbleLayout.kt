package com.opentalk.android.bubble

import kotlin.math.ceil
import kotlin.math.floor

/** A window box in integer screen px. */
data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top

    fun contains(o: Box): Boolean = o.left >= left && o.top >= top && o.right <= right && o.bottom <= bottom

    fun union(o: Box): Box = Box(minOf(left, o.left), minOf(top, o.top), maxOf(right, o.right), maxOf(bottom, o.bottom))
}

/** Mutable float rectangle (the layout and the renderer share instances; nothing is allocated per frame). */
class FRect {
    var l = 0f
    var t = 0f
    var r = 0f
    var b = 0f

    val w: Float get() = r - l
    val h: Float get() = b - t
    val cx: Float get() = (l + r) * 0.5f
    val cy: Float get() = (t + b) * 0.5f

    fun set(l: Float, t: Float, r: Float, b: Float) {
        this.l = l
        this.t = t
        this.r = r
        this.b = b
    }

    fun set(o: FRect) = set(o.l, o.t, o.r, o.b)

    fun contains(x: Float, y: Float): Boolean = x >= l && x <= r && y >= t && y <= b
}

/**
 * Pure geometry of the overlay (PLAN 7.1 / 7.2, port of `pill/model.rs` `geometry`). Everything is in screen px;
 * `unit` = px per desktop logical px = `density * size_dp / 40` (the user's size scales the whole group).
 *
 * The anchor is the centre of the idle circle. The capsule keeps the circle's OUTER edge fixed and grows toward the
 * screen centre; the cancel button and the app bubble sit on the same inward side (pill, cancel, app bubble);
 * the toast is centred over the pill, 8 above it (below it when that would leave the screen), kept 4 inside the screen.
 */
object BubbleLayout {
    const val IDLE = 40f
    const val REC_W = 98f
    const val REC_H = 36f
    const val GAP = 8f
    const val TOAST_H = 28f
    const val TOAST_MARGIN = 4f

    /** Room around the visible parts for the drop shadow and the glow halo. */
    const val BOX_MARGIN = 10f

    /** Size the cancel button and the toast grow from. */
    const val POP_FROM = 0.6f

    /** The spring overshoots to about 1.1; the box reserves 1.25 like the desktop clamp. */
    const val MAX_E = 1.25f

    /** Distance of the snapped bubble from the screen edge (dp, not scaled by the bubble size). */
    const val EDGE_MARGIN_DP = 8f

    /** Mutable inputs. */
    class Params {
        var unit = 1f
        var side = SnapMath.Edge.RIGHT
        var anchorX = 0f
        var anchorY = 0f

        /** 0 = idle circle, 1 = recording capsule. */
        var compact = 0f
        var cancelE = 0f
        var bubbleT = 0f
        var toastE = 0f

        /** Toast width at rest in logical px (0 = no toast). */
        var toastW = 0f
        var screenW = 0f
        var screenH = 0f
        var insetTop = 0f

        fun copyFrom(o: Params) {
            unit = o.unit
            side = o.side
            anchorX = o.anchorX
            anchorY = o.anchorY
            compact = o.compact
            cancelE = o.cancelE
            bubbleT = o.bubbleT
            toastE = o.toastE
            toastW = o.toastW
            screenW = o.screenW
            screenH = o.screenH
            insetTop = o.insetTop
        }
    }

    /** Mutable output. */
    class Geometry {
        val pill = FRect()
        var cancelCx = 0f
        var cancelCy = 0f
        var cancelR = 0f
        var appCx = 0f
        var appCy = 0f
        var appR = 0f
        val toast = FRect()
        var toastBelow = false

        /** Inward direction on the x axis: -1 when docked right, +1 when docked left. */
        var dir = -1f
    }

    fun compute(p: Params, g: Geometry) {
        val u = p.unit
        val c = p.compact.coerceIn(0f, 1f)
        val w = (IDLE + (REC_W - IDLE) * c) * u
        val h = (IDLE + (REC_H - IDLE) * c) * u
        val half = IDLE * u * 0.5f
        val dir = if (p.side == SnapMath.Edge.RIGHT) -1f else 1f
        g.dir = dir
        if (p.side == SnapMath.Edge.RIGHT) {
            val r = p.anchorX + half
            g.pill.set(r - w, p.anchorY - h / 2f, r, p.anchorY + h / 2f)
        } else {
            val l = p.anchorX - half
            g.pill.set(l, p.anchorY - h / 2f, l + w, p.anchorY + h / 2f)
        }
        val inward = if (p.side == SnapMath.Edge.RIGHT) g.pill.l else g.pill.r
        val rad = h / 2f
        val gap = GAP * u

        // cancel button: poured out of the pill's inward end, growing from POP_FROM
        val ce = p.cancelE.coerceIn(0f, MAX_E)
        g.cancelCx = inward + dir * (-rad + ce * (gap + 2f * rad))
        g.cancelCy = p.anchorY
        g.cancelR = rad * (POP_FROM + (1f - POP_FROM) * ce)

        // app bubble: beyond the cancel slot, grows from nothing
        val bt = p.bubbleT.coerceIn(0f, 1f)
        g.appR = rad * bt
        g.appCx = inward + dir * (ce * (gap + 2f * rad) + gap + g.appR)
        g.appCy = p.anchorY

        // toast
        val te = p.toastE.coerceIn(0f, MAX_E)
        val h1 = TOAST_H * u
        val w1 = minOf(p.toastW * u, p.screenW - 2f * TOAST_MARGIN * u).coerceAtLeast(0f)
        val w0 = minOf(g.pill.w, w1) * POP_FROM
        val h0 = h1 * POP_FROM
        val tw = w0 + (w1 - w0) * te
        val th = h0 + (h1 - h0) * te
        val lo = TOAST_MARGIN * u + w1 * 0.5f
        val restCx = g.pill.cx.coerceIn(lo, maxOf(lo, p.screenW - lo))
        val cx = g.pill.cx + (restCx - g.pill.cx) * minOf(te, 1f)
        val restTop = p.anchorY - half - gap - h1
        g.toastBelow = restTop < p.insetTop + TOAST_MARGIN * u
        val restCy = if (g.toastBelow) g.pill.b + gap + h1 * 0.5f else g.pill.t - gap - h1 * 0.5f
        val cy = g.pill.cy + (restCy - g.pill.cy) * te
        g.toast.set(cx - tw / 2f, cy - th / 2f, cx + tw / 2f, cy + th / 2f)
    }

    /** What the window must be able to hold. */
    class Want(
        val compact: Float,
        val cancel: Boolean,
        val app: Boolean,
        /** Toast width at rest in logical px, 0 for none. */
        val toastW: Float,
    )

    private val scratchParams = Params()
    private val scratchGeometry = Geometry()

    /**
     * The window box for [want] around the anchor in [p] (screen and anchor fields are read, the animated fields are
     * replaced by their maxima). The result holds every part at full extent including the spring overshoot, plus
     * [BOX_MARGIN]; it is what `BubbleWindow.resize` is asked for. Not thread safe (UI thread only).
     */
    fun windowBox(p: Params, want: Want): Box {
        val q = scratchParams
        q.copyFrom(p)
        q.compact = want.compact
        q.cancelE = if (want.cancel) MAX_E else 0f
        q.bubbleT = if (want.app) 1f else 0f
        q.toastW = want.toastW
        q.toastE = if (want.toastW > 0f) MAX_E else 0f
        val g = scratchGeometry
        compute(q, g)
        var l = g.pill.l
        var t = g.pill.t
        var r = g.pill.r
        var b = g.pill.b
        if (want.cancel) {
            l = minOf(l, g.cancelCx - g.cancelR)
            r = maxOf(r, g.cancelCx + g.cancelR)
            t = minOf(t, g.cancelCy - g.cancelR)
            b = maxOf(b, g.cancelCy + g.cancelR)
        }
        if (want.app) {
            l = minOf(l, g.appCx - g.appR)
            r = maxOf(r, g.appCx + g.appR)
            t = minOf(t, g.appCy - g.appR)
            b = maxOf(b, g.appCy + g.appR)
        }
        if (want.toastW > 0f) {
            l = minOf(l, g.toast.l)
            r = maxOf(r, g.toast.r)
            t = minOf(t, g.toast.t)
            b = maxOf(b, g.toast.b)
        }
        val m = BOX_MARGIN * p.unit
        return Box(floor(l - m).toInt(), floor(t - m).toInt(), ceil(r + m).toInt(), ceil(b + m).toInt())
    }

    /** The idle circle's box (a bubble with nothing else visible). */
    fun idleBox(p: Params): Box = windowBox(p, Want(compact = 0f, cancel = false, app = false, toastW = 0f))

    /** Anchor ([Params.anchorX], [Params.anchorY]) of a bubble docked to [edge] at [yFraction] of the usable height. */
    fun anchorFor(edge: SnapMath.Edge, yFraction: Float, unit: Float, density: Float, screenW: Float, screenH: Float, insetTop: Float, insetBottom: Float, out: Params) {
        val d = IDLE * unit
        out.anchorX = SnapMath.snappedX(edge, screenW, d, EDGE_MARGIN_DP * density) + d / 2f
        out.anchorY = SnapMath.fractionToY(yFraction, d, insetTop, insetBottom, screenH) + d / 2f
    }
}
