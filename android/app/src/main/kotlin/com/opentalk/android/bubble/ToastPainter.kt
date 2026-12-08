package com.opentalk.android.bubble

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import com.opentalk.android.bubble.anim.GlowMath

/**
 * Paints the toast capsule that pops out of the bubble: a glass capsule, a check ("Copied") or a red circled "!"
 * (errors), the title, and a trailing retry arrow when a tap retries (PLAN 7.2: height 28, side padding 16, icon slot 9,
 * icon-label gap 5, retry icon 12, font 11 weight 500). Measuring and ellipsising live here too ([spec]); executing a
 * tap lives in [ToastActions]. No allocation in [draw].
 */
class ToastPainter(private val glass: GlassPainter) {
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, FONT_WEIGHT, false)
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val arc = RectF()
    private var fontUnit = -1f
    private var textOffset = 0f

    private fun ensureFont(unit: Float) {
        if (unit == fontUnit) return
        fontUnit = unit
        text.textSize = FONT_PX * unit
        val fm = text.fontMetrics
        textOffset = -(fm.ascent + fm.descent) / 2f
    }

    /** Width in logical px of a capsule whose label measures [labelW] logical px. */
    fun widthFor(labelW: Float, retry: Boolean): Float =
        PAD * 2f + ICON + GAP + labelW + if (retry) GAP + RETRY else 0f

    /**
     * Builds the spec for [label], cut with an ellipsis when the capsule would not fit in [maxWidth] logical px.
     * Measurement uses the capsule's own font at [unit].
     */
    fun spec(id: Long, isError: Boolean, label: String, retry: Boolean, holdMs: Long, maxWidth: Float, unit: Float): ToastSpec {
        ensureFont(unit)
        var shown = label.trim()
        fun widthOf(l: String) = widthFor(text.measureText(l) / unit, retry)
        var w = widthOf(shown)
        while (w > maxWidth && shown.length > 1) {
            shown = shown.trimEnd('\u2026').dropLast(1).trimEnd() + "\u2026"
            w = widthOf(shown)
        }
        return ToastSpec(id, isError, shown, retry, minOf(w, maxWidth), holdMs)
    }

    /** Draws the capsule inside [r] (already positioned and sized by the layout for emergence [e]). */
    fun draw(c: Canvas, r: FRect, e: Float, spec: ToastSpec, held: Boolean, theme: BubbleTheme, unit: Float) {
        ensureFont(unit)
        val e1 = minOf(e, 1f)
        val alpha = smooth(e1 / 0.45f)
        glass.round(c, r.l, r.t, r.r, r.b, r.h / 2f, alpha, 1f, theme, unit)
        val content = ((e1 - 0.35f) / 0.65f).coerceIn(0f, 1f)
        if (content <= 0.004f) return
        val labelW = text.measureText(spec.label)
        val retryW = if (spec.retry) (GAP + RETRY) * unit else 0f
        val x0 = r.cx - ((ICON + GAP) * unit + labelW + retryW) / 2f
        val cy = r.cy
        val fg = GlowMath.withAlpha(theme.fg, content)
        if (spec.isError) {
            val ix = x0 + ICON * unit / 2f
            val red = GlowMath.withAlpha(theme.error, content)
            line.color = red
            line.strokeWidth = 1.3f * unit
            c.drawCircle(ix, cy, (ICON / 2f + 0.6f) * unit, line)
            line.strokeWidth = 1.4f * unit
            c.drawLine(ix, cy - 2.6f * unit, ix, cy + 0.5f * unit, line)
            dot.color = red
            c.drawCircle(ix, cy + 2.6f * unit, 0.75f * unit, dot)
        } else {
            line.color = fg
            line.strokeWidth = 1.6f * unit
            path.reset()
            path.moveTo(x0, cy)
            path.lineTo(x0 + 3.2f * unit, cy + 3f * unit)
            path.lineTo(x0 + ICON * unit, cy - 3.6f * unit)
            c.drawPath(path, line)
        }
        text.color = fg
        val tx = x0 + (ICON + GAP) * unit
        c.drawText(spec.label, tx, cy + textOffset, text)
        if (spec.retry) {
            val rx = tx + labelW + GAP * unit
            drawRetry(c, rx + RETRY * unit / 2f, cy, GlowMath.withAlpha(if (held) theme.fg else theme.mutedFg, content), unit)
        }
    }

    /** A circular arrow, 12 units wide. */
    private fun drawRetry(c: Canvas, cx: Float, cy: Float, color: Int, unit: Float) {
        val r = 4.2f * unit
        line.color = color
        line.strokeWidth = 1.5f * unit
        arc.set(cx - r, cy - r, cx + r, cy + r)
        c.drawArc(arc, -50f, 280f, false, line)
        // arrow head at the start of the arc (upper right)
        val hx = cx + r * 0.64f
        val hy = cy - r * 0.77f
        path.reset()
        path.moveTo(hx + 2.4f * unit, hy - 0.2f * unit)
        path.lineTo(hx, hy)
        path.lineTo(hx + 0.4f * unit, hy - 2.6f * unit)
        c.drawPath(path, line)
    }

    private fun smooth(x: Float): Float {
        val v = x.coerceIn(0f, 1f)
        return v * v * (3f - 2f * v)
    }

    companion object {
        const val PAD = 16f
        const val ICON = 9f
        const val GAP = 5f
        const val RETRY = 12f
        const val FONT_PX = 11f
        const val FONT_WEIGHT = 500
    }
}
