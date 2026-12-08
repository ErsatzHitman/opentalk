package com.opentalk.android.bubble

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import com.opentalk.android.bubble.anim.GlowMath
import com.opentalk.android.bubble.anim.WaveformModel
import com.opentalk.android.model.UiPhase

/**
 * The translucent "glass" surface every part of the overlay shares: a blurred drop shadow (clipped out of the shape so
 * the frost stays clean), the frost fill, a top rim highlight and a 1 unit border. Backdrop blur is not available to an
 * overlay window, so the frost tokens do the work (PLAN 7.3). Every call reuses the member paints: no allocation.
 */
class GlassPainter {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rect = RectF()
    private var blurUnit = -1f

    private fun ensureBlur(unit: Float) {
        if (unit == blurUnit) return
        blurUnit = unit
        shadow.maskFilter = BlurMaskFilter(SHADOW_BLUR * unit, BlurMaskFilter.Blur.NORMAL)
    }

    /** Draws a rounded glass box. [alpha] scales everything, [edge] the border (0.6 while thinking). */
    fun round(c: Canvas, l: Float, t: Float, r: Float, b: Float, radius: Float, alpha: Float, edge: Float, theme: BubbleTheme, unit: Float) {
        if (alpha <= 0.004f || r - l < 0.5f || b - t < 0.5f) return
        ensureBlur(unit)
        rect.set(l, t, r, b)
        // shadow, only outside the shape
        path.reset()
        path.addRoundRect(rect, radius, radius, Path.Direction.CW)
        c.save()
        c.clipOutPath(path)
        shadow.color = GlowMath.withAlpha(theme.shadow, alpha)
        c.translate(0f, SHADOW_DY * unit)
        c.drawRoundRect(rect, radius, radius, shadow)
        c.restore()
        // frost
        fill.color = GlowMath.withAlpha(theme.frost, alpha)
        c.drawRoundRect(rect, radius, radius, fill)
        // rim highlight along the top
        val inset = 1f * unit
        rect.set(l + inset, t + inset, r - inset, b - inset)
        c.save()
        c.clipRect(l, t, r, t + (b - t) * 0.35f)
        line.strokeWidth = unit
        line.color = GlowMath.withAlpha(0xFFFFFFFF.toInt(), (if (theme.dark) 0.14f else 0.55f) * alpha)
        c.drawRoundRect(rect, radius - inset, radius - inset, line)
        c.restore()
        // border
        val half = 0.5f * unit
        rect.set(l + half, t + half, r - half, b - half)
        line.strokeWidth = unit
        line.color = GlowMath.withAlpha(theme.border, edge * alpha)
        c.drawRoundRect(rect, radius - half, radius - half, line)
    }

    companion object {
        const val SHADOW_BLUR = 4.5f
        const val SHADOW_DY = 3f
    }
}

/**
 * Draws one frame of the overlay from a [BubbleScene] and a [BubbleLayout.Geometry] (PLAN 7.3). Nothing is allocated in
 * [draw]: paints, paths, matrices and rects are members, gradients are rebuilt only when the unit changes.
 */
class BubbleRenderer {
    private val glass = GlassPainter()
    val toastPainter = ToastPainter(glass)

    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val cometPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val rect = RectF()
    private val dst = RectF()
    private val matrix = Matrix()
    private var gradientUnit = -1f
    private var halo: RadialGradient? = null
    private var ring: SweepGradient? = null
    private var comet: SweepGradient? = null

    /** The foreground app's icon and the one it replaces while cross-fading (null = none). Set by the view. */
    var icon: Bitmap? = null
    var previousIcon: Bitmap? = null

    private fun ensureGradients(unit: Float) {
        if (unit == gradientUnit) return
        gradientUnit = unit
        halo = RadialGradient(0f, 0f, GlowMath.GLOW_RADIUS * unit, GlowMath.HALO_COLORS, GlowMath.HALO_POSITIONS, Shader.TileMode.CLAMP)
        ring = SweepGradient(0f, 0f, GlowMath.RING_COLORS, GlowMath.RING_POSITIONS)
        comet = SweepGradient(0f, 0f, GlowMath.COMET_COLORS, GlowMath.COMET_POSITIONS)
        haloPaint.shader = halo
        ringPaint.shader = ring
        cometPaint.shader = comet
    }

    /**
     * Draws the frame. [g] holds the screen-space rects, [tx] / [ty] is the window's top-left (subtracted), [opacity] the
     * user's idle opacity (blends to 1 as the bubble becomes active).
     */
    fun draw(c: Canvas, g: BubbleLayout.Geometry, s: BubbleScene, theme: BubbleTheme, unit: Float, opacity: Float, tx: Float, ty: Float) {
        ensureGradients(unit)
        c.save()
        c.translate(-tx, -ty)
        val active = maxOf(s.compact, minOf(s.cancelE, 1f), s.glow, if (s.phase != UiPhase.IDLE) 1f else 0f)
        val a = opacity + (1f - opacity) * active
        if (s.glow > 0.002f) drawGlow(c, g, s, theme, unit, a)
        if (s.cancelE > 0.003f) drawCancel(c, g, s, theme, unit, a)
        if (s.bubbleT > 0.003f) drawApp(c, g, s, theme, unit, a)
        drawPill(c, g, s, theme, unit, a)
        val toast = s.toast
        if (toast != null && s.toastE > 0.003f) toastPainter.draw(c, g.toast, s.toastE, toast, s.toastHeld, theme, unit)
        c.restore()
    }

    // --- glow ----------------------------------------------------------------------------------------

    private fun drawGlow(c: Canvas, g: BubbleLayout.Geometry, s: BubbleScene, theme: BubbleTheme, unit: Float, a: Float) {
        val p = g.pill
        val cx = p.cx
        val cy = p.cy
        val elapsed = s.glowElapsed
        val angle = if (elapsed >= 0.0) GlowMath.sweepRotationDeg(elapsed) else -90f
        val bo = if (elapsed >= 0.0) GlowMath.breatheOpacity(elapsed) else 1f
        val bs = if (elapsed >= 0.0) GlowMath.breatheScale(elapsed) else 1f
        val r = GlowMath.GLOW_RADIUS * unit
        // halo: scaled about the centre to the pill's box, breathing
        c.save()
        c.translate(cx, cy)
        c.scale((p.w + 8f * unit) / (2f * r) * bs, (p.h + 8f * unit) / (2f * r) * bs)
        haloPaint.alpha = (255f * theme.haloOpacity * bo * s.glow * a).toInt().coerceIn(0, 255)
        c.drawCircle(0f, 0f, r, haloPaint)
        c.restore()
        // conic ring peeking out from under the pill, and the comet that rides it
        matrix.setRotate(angle)
        matrix.postTranslate(cx, cy)
        ring?.setLocalMatrix(matrix)
        comet?.setLocalMatrix(matrix)
        val outset = (GlowMath.RING_OUTSET - GlowMath.RING_THICKNESS / 2f) * unit
        rect.set(p.l - outset, p.t - outset, p.r + outset, p.b + outset)
        ringPaint.strokeWidth = GlowMath.RING_THICKNESS * unit
        ringPaint.alpha = (255f * s.glow * a).toInt().coerceIn(0, 255)
        c.drawRoundRect(rect, rect.height() / 2f, rect.height() / 2f, ringPaint)
        val cometOutset = 3f * unit
        rect.set(p.l - cometOutset, p.t - cometOutset, p.r + cometOutset, p.b + cometOutset)
        cometPaint.strokeWidth = 5f * unit
        cometPaint.alpha = (255f * theme.cometOpacity * s.glow * a).toInt().coerceIn(0, 255)
        c.drawRoundRect(rect, rect.height() / 2f, rect.height() / 2f, cometPaint)
    }

    // --- cancel button -------------------------------------------------------------------------------

    private fun drawCancel(c: Canvas, g: BubbleLayout.Geometry, s: BubbleScene, theme: BubbleTheme, unit: Float, a: Float) {
        val e = minOf(s.cancelE, 1f)
        val alpha = smooth(e / 0.45f) * a
        val r = g.cancelR
        glass.round(c, g.cancelCx - r, g.cancelCy - r, g.cancelCx + r, g.cancelCy + r, r, alpha, s.edge, theme, unit)
        val glyph = ((e - 0.35f) / 0.65f).coerceIn(0f, 1f) * a
        if (glyph <= 0.004f) return
        val k = 13f / 24f * unit
        val ext = 7f * k
        stroke.strokeWidth = 2.5f * k
        stroke.color = GlowMath.withAlpha(if (s.cancelPressed) theme.fg else theme.mutedFg, glyph)
        c.drawLine(g.cancelCx - ext, g.cancelCy - ext, g.cancelCx + ext, g.cancelCy + ext, stroke)
        c.drawLine(g.cancelCx - ext, g.cancelCy + ext, g.cancelCx + ext, g.cancelCy - ext, stroke)
    }

    // --- app bubble ----------------------------------------------------------------------------------

    private fun drawApp(c: Canvas, g: BubbleLayout.Geometry, s: BubbleScene, theme: BubbleTheme, unit: Float, a: Float) {
        val r = g.appR
        val alpha = s.bubbleT * a
        glass.round(c, g.appCx - r, g.appCy - r, g.appCx + r, g.appCy + r, r, alpha, s.edge, theme, unit)
        val half = r * 0.6f // the icon is about 60 % of the diameter
        dst.set(g.appCx - half, g.appCy - half, g.appCx + half, g.appCy + half)
        val prev = previousIcon
        val cur = icon
        if (prev != null && s.iconMix < 0.999f) {
            bitmapPaint.alpha = ((1f - s.iconMix) * alpha * 255f).toInt().coerceIn(0, 255)
            c.drawBitmap(prev, null, dst, bitmapPaint)
        }
        if (cur != null) {
            bitmapPaint.alpha = ((if (prev != null) s.iconMix else 1f) * alpha * 255f).toInt().coerceIn(0, 255)
            c.drawBitmap(cur, null, dst, bitmapPaint)
        }
    }

    // --- pill ----------------------------------------------------------------------------------------

    // contents layout of the pill, shared by drawPill and laneBounds (logo, then the waveform lane)
    private var logoX = 0f
    private var laneX = 0f
    private var laneW = 0f

    private fun layoutContents(g: BubbleLayout.Geometry, s: BubbleScene, unit: Float) {
        val p = g.pill
        val comp = s.compact
        val avail = p.w - 2f * unit - 6f * comp * unit
        val total = LOGO_SLOT * unit + 6f * comp * unit + LANE_W * comp * unit
        logoX = p.l + unit + (avail - total) * 0.5f
        laneX = logoX + LOGO_SLOT * unit + 6f * comp * unit
        laneW = LANE_W * comp * unit
    }

    /** The waveform lane in screen px, for partial invalidation of steady recording frames. */
    fun laneBounds(g: BubbleLayout.Geometry, s: BubbleScene, unit: Float, out: android.graphics.Rect) {
        layoutContents(g, s, unit)
        val cy = g.pill.cy
        out.set(
            kotlin.math.floor(laneX - unit).toInt(),
            kotlin.math.floor(cy - LANE_H * unit * 0.5f - unit).toInt(),
            kotlin.math.ceil(laneX + laneW + unit).toInt(),
            kotlin.math.ceil(cy + LANE_H * unit * 0.5f + unit).toInt(),
        )
    }

    private fun drawPill(c: Canvas, g: BubbleLayout.Geometry, s: BubbleScene, theme: BubbleTheme, unit: Float, a: Float) {
        val p = g.pill
        glass.round(c, p.l, p.t, p.r, p.b, p.h / 2f, a, s.edge, theme, unit)
        layoutContents(g, s, unit)
        val cy = p.cy
        drawLogo(c, logoX, cy, theme.fg, s.logoAlpha * a, unit)
        if (s.waveAlpha > 0.003f && laneW > 0.5f) {
            val barsLeft = laneX + laneW * 0.5f - LANE_W * unit * 0.5f
            val clip = laneW < (LANE_W - 0.01f) * unit
            c.save()
            if (clip) c.clipRect(laneX, cy - LANE_H * unit * 0.5f, laneX + laneW, cy + LANE_H * unit * 0.5f)
            ink.color = GlowMath.withAlpha(theme.fg, s.waveAlpha * a)
            for (i in 0 until WaveformModel.BARS) {
                val bx = barsLeft + (i * 5f + 1f) * unit
                val hh = s.heights[i] * unit * 0.5f
                rect.set(bx - unit, cy - hh, bx + unit, cy + hh)
                c.drawRoundRect(rect, unit, unit, ink)
            }
            c.restore()
        }
    }

    /** The voice logo: ring r=10 and three bars in the 24 unit box scaled to the 22 unit slot, stroke 2, round caps. */
    private fun drawLogo(c: Canvas, x: Float, cy: Float, color: Int, alpha: Float, unit: Float) {
        if (alpha <= 0.004f) return
        val k = LOGO_SLOT / 24f * unit
        val cx = x + 12f * k
        stroke.strokeWidth = 2f * k
        stroke.color = GlowMath.withAlpha(color, alpha)
        stroke.style = Paint.Style.STROKE
        c.drawCircle(cx, cy, 10f * k, stroke)
        c.drawLine(x + 8.75f * k, cy + (10f - 12f) * k, x + 8.75f * k, cy + (14f - 12f) * k, stroke)
        c.drawLine(x + 12f * k, cy + (8f - 12f) * k, x + 12f * k, cy + (16f - 12f) * k, stroke)
        c.drawLine(x + 15.25f * k, cy + (10f - 12f) * k, x + 15.25f * k, cy + (14f - 12f) * k, stroke)
    }

    private fun smooth(x: Float): Float {
        val v = x.coerceIn(0f, 1f)
        return v * v * (3f - 2f * v)
    }

    companion object {
        const val LOGO_SLOT = 22f
        const val LANE_W = 52f
        const val LANE_H = 24f
    }
}
