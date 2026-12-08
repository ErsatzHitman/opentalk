package com.opentalk.android.bubble

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import com.opentalk.android.util.OtLog

/**
 * The long-press menu (PLAN 7.4: Settings, History, Cancel only while busy, Hide). It lives in its own window of the
 * bubble's host: `FLAG_NOT_FOCUSABLE` like the bubble (the target app keeps its IME) plus `FLAG_WATCH_OUTSIDE_TOUCH`, so a
 * touch anywhere else closes it.
 */
class QuickMenu(
    private val context: Context,
    private val windows: OverlayWindows,
) {
    class Item(@StringRes val label: Int, val onClick: () -> Unit)

    private var root: MenuRoot? = null
    private var manager: WindowManager? = null
    private var onClosed: (() -> Unit)? = null

    val isShown: Boolean get() = root != null

    /**
     * Shows [items] next to the bubble centred at ([anchorX], [anchorY]): on the screen-centre side, below it unless that
     * leaves the screen. [onClosed] runs once when the menu goes away for any reason.
     */
    fun show(items: List<Item>, theme: BubbleTheme, anchorX: Float, anchorY: Float, bubbleRadius: Float, side: SnapMath.Edge, screen: ScreenInfo, onClosed: () -> Unit): Boolean {
        dismiss()
        val kind = windows.kind()
        if (kind == OverlayWindows.Kind.NONE) return false
        val wm = windows.windowManager(kind) ?: return false
        val density = context.resources.displayMetrics.density
        val menu = MenuRoot(context) { dismiss() }
        menu.orientation = LinearLayout.VERTICAL
        val bg = GradientDrawable().apply {
            setColor(theme.menuSurface)
            cornerRadius = 14f * density
            setStroke(density.toInt().coerceAtLeast(1), theme.border)
        }
        menu.background = bg
        menu.elevation = 8f * density
        menu.setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
        for (item in items) {
            val row = TextView(context).apply {
                text = context.getString(item.label)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(theme.fg)
                gravity = Gravity.CENTER_VERTICAL
                minHeight = (48 * density).toInt()
                minWidth = (176 * density).toInt()
                setPadding((18 * density).toInt(), 0, (18 * density).toInt(), 0)
                background = RippleDrawable(ColorStateList.valueOf(0x22000000), null, ColorDrawable(Color.WHITE))
                setOnClickListener {
                    dismiss()
                    item.onClick()
                }
            }
            menu.addView(row, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        menu.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val w = menu.measuredWidth
        val h = menu.measuredHeight
        val gap = 8 * density
        val x = if (side == SnapMath.Edge.RIGHT) anchorX + bubbleRadius - w else anchorX - bubbleRadius
        val below = anchorY + bubbleRadius + gap + h <= screen.height - screen.insetBottom
        val y = if (below) anchorY + bubbleRadius + gap else anchorY - bubbleRadius - gap - h
        val p = windows.params(kind, extraFlags = WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)
        p.width = w
        p.height = h
        p.x = x.coerceIn(0f, (screen.width - w).toFloat().coerceAtLeast(0f)).toInt()
        p.y = y.coerceIn(screen.insetTop.toFloat(), (screen.height - screen.insetBottom - h).toFloat().coerceAtLeast(0f)).toInt()
        try {
            wm.addView(menu, p)
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "quick menu refused", e)
            return false
        }
        root = menu
        manager = wm
        this.onClosed = onClosed
        return true
    }

    fun dismiss() {
        val r = root ?: return
        root = null
        try {
            manager?.removeViewImmediate(r)
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "quick menu already gone", e)
        }
        manager = null
        val cb = onClosed
        onClosed = null
        cb?.invoke()
    }

    private class MenuRoot(context: Context, private val onOutside: () -> Unit) : LinearLayout(context) {
        // Only reacts to ACTION_OUTSIDE (close); clicks are handled by the row views.
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                onOutside()
                return true
            }
            return super.onTouchEvent(event)
        }
    }

    private companion object {
        const val TAG = "QuickMenu"
    }
}
