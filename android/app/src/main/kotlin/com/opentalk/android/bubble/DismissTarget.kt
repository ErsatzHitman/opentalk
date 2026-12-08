package com.opentalk.android.bubble

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import android.view.WindowManager
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.opentalk.android.bubble.anim.GlowMath
import com.opentalk.android.util.OtLog

/**
 * The "X" that appears at the bottom centre while the bubble is dragged (PLAN 7.4): a 56 dp frost circle in a small,
 * non-touchable window of the same host as the bubble, springing in. The bubble magnetises within [MAGNET_DP] of it;
 * releasing within [HIT_DP] hides the bubble.
 */
class DismissTarget(
    private val context: Context,
    private val windows: OverlayWindows,
) {
    private val density = context.resources.displayMetrics.density
    private val view = TargetView(context)
    private var manager: WindowManager? = null
    private var shown = false

    val isShown: Boolean get() = shown
    private var magnetized = false

    /** Centre of the circle in screen px (valid while shown). */
    var centerX = 0f
        private set
    var centerY = 0f
        private set

    val radiusPx: Float get() = DIAMETER_DP * density / 2f
    val hitRadiusPx: Float get() = HIT_DP * density
    val magnetRadiusPx: Float get() = MAGNET_DP * density

    fun show(screen: ScreenInfo, theme: BubbleTheme): Boolean {
        if (shown) return true
        val kind = windows.kind()
        if (kind == OverlayWindows.Kind.NONE) return false
        val wm = windows.windowManager(kind) ?: return false
        val box = ((DIAMETER_DP + 2 * PAD_DP) * density).toInt()
        centerX = screen.width / 2f
        centerY = screen.height - screen.insetBottom - (BOTTOM_DP + DIAMETER_DP / 2f) * density
        val p = windows.params(kind, notTouchable = true)
        p.width = box
        p.height = box
        p.x = (centerX - box / 2f).toInt()
        p.y = (centerY - box / 2f).toInt()
        view.theme = theme
        view.density = density
        cancelSprings()
        view.scaleX = 0f
        view.scaleY = 0f
        try {
            wm.addView(view, p)
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "dismiss target refused", e)
            return false
        }
        manager = wm
        shown = true
        springTo(1f)
        return true
    }

    fun setMagnetized(on: Boolean) {
        if (!shown || on == magnetized) return
        magnetized = on
        springTo(if (on) 1.18f else 1f)
    }

    fun hide() {
        if (!shown) return
        shown = false
        magnetized = false
        cancelSprings()
        try {
            manager?.removeViewImmediate(view)
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "dismiss target already gone", e)
        }
        manager = null
    }

    // One spring per property, created once: a new spring on every magnet toggle would leave several running on the same
    // property with different targets, and whichever ended last would decide the final scale.
    private val springX: SpringAnimation = newSpring(DynamicAnimation.SCALE_X)
    private val springY: SpringAnimation = newSpring(DynamicAnimation.SCALE_Y)

    private fun newSpring(prop: androidx.dynamicanimation.animation.FloatPropertyCompat<View>): SpringAnimation =
        SpringAnimation(view, prop).apply {
            spring = SpringForce().apply {
                dampingRatio = 0.6f
                stiffness = SpringForce.STIFFNESS_MEDIUM
            }
        }

    private fun springTo(scale: Float) {
        springX.animateToFinalPosition(scale)
        springY.animateToFinalPosition(scale)
    }

    private fun cancelSprings() {
        if (springX.isRunning) springX.cancel()
        if (springY.isRunning) springY.cancel()
    }

    private class TargetView(context: Context) : View(context) {
        var theme: BubbleTheme = BubbleTheme.LIGHT
        var density = 1f
        private val glass = GlassPainter()
        private val x = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = DIAMETER_DP * density / 2f
            glass.round(canvas, cx - r, cy - r, cx + r, cy + r, r, 1f, 1f, theme, density)
            val ext = 7f * density
            x.strokeWidth = 2.5f * density
            x.color = GlowMath.withAlpha(theme.fg, 1f)
            canvas.drawLine(cx - ext, cy - ext, cx + ext, cy + ext, x)
            canvas.drawLine(cx - ext, cy + ext, cx + ext, cy - ext, x)
        }
    }

    companion object {
        const val DIAMETER_DP = 56f
        const val PAD_DP = 14f
        const val BOTTOM_DP = 48f

        /** The bubble is pulled toward the X inside this radius. */
        const val MAGNET_DP = 72f

        /** Releasing within this distance of the centre dismisses. */
        const val HIT_DP = 40f
        private const val TAG = "DismissTarget"
    }
}
