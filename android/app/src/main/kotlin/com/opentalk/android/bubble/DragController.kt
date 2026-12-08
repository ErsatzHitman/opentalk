package com.opentalk.android.bubble

import android.os.Handler
import android.view.MotionEvent
import kotlin.math.hypot

/**
 * The gesture state machine of the bubble (PLAN 7.4), pure and driven with explicit timestamps:
 * press then move beyond the slop is a drag (and never a tap); an up within the slop before the long-press timeout is a
 * tap; no movement for the long-press timeout opens the menu; a system cancel ends a drag, it is never a tap.
 */
class GestureRecognizer(
    private val slopPx: Float,
    private val longPressMs: Long,
    private val listener: Listener,
) {
    interface Listener {
        fun onTap()
        fun onLongPress()
        fun onDragStart(x: Float, y: Float)
        fun onDragMove(x: Float, y: Float)

        /** [cancelled] is true when the system cancelled the gesture (for example the back gesture took the edge swipe). */
        fun onDragEnd(x: Float, y: Float, cancelled: Boolean)
    }

    enum class State { IDLE, PRESSED, DRAGGING, LONG_PRESSED }

    var state = State.IDLE
        private set
    private var downX = 0f
    private var downY = 0f
    private var downT = 0L

    fun down(x: Float, y: Float, t: Long) {
        state = State.PRESSED
        downX = x
        downY = y
        downT = t
    }

    fun move(x: Float, y: Float, t: Long) {
        when (state) {
            State.PRESSED -> {
                if (hypot(x - downX, y - downY) > slopPx) {
                    state = State.DRAGGING
                    listener.onDragStart(downX, downY)
                    listener.onDragMove(x, y)
                } else {
                    checkLongPress(t)
                }
            }
            State.DRAGGING -> listener.onDragMove(x, y)
            else -> Unit
        }
    }

    /** Fires the long press when the finger has rested for the timeout (checked against [t]). */
    fun checkLongPress(t: Long) {
        if (t - downT >= longPressMs) fireLongPress()
    }

    /** The controller's timer ran out while the finger is still down and has not left the slop. */
    fun fireLongPress() {
        if (state == State.PRESSED) {
            state = State.LONG_PRESSED
            listener.onLongPress()
        }
    }

    fun up(x: Float, y: Float, t: Long) {
        when (state) {
            State.PRESSED -> {
                val within = hypot(x - downX, y - downY) <= slopPx
                state = State.IDLE
                if (!within) return
                if (t - downT >= longPressMs) {
                    listener.onLongPress()
                } else {
                    listener.onTap()
                }
            }
            State.DRAGGING -> {
                state = State.IDLE
                listener.onDragEnd(x, y, false)
            }
            else -> state = State.IDLE
        }
    }

    fun cancel(x: Float, y: Float) {
        val was = state
        state = State.IDLE
        if (was == State.DRAGGING) listener.onDragEnd(x, y, true)
    }
}

/**
 * Android wrapper around [GestureRecognizer]: feeds it raw screen coordinates (the window moves under the finger, so view
 * coordinates would drift) and runs the long-press timer on [handler].
 */
class DragController(
    slopPx: Float,
    private val longPressMs: Long,
    private val handler: Handler,
    listener: GestureRecognizer.Listener,
) {
    private val recognizer = GestureRecognizer(slopPx, longPressMs, listener)
    private val longPress = Runnable { recognizer.fireLongPress() }

    val state: GestureRecognizer.State get() = recognizer.state

    /** Handles an event whose DOWN landed on the bubble. */
    fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                recognizer.down(ev.rawX, ev.rawY, ev.eventTime)
                handler.removeCallbacks(longPress)
                handler.postDelayed(longPress, longPressMs)
            }
            MotionEvent.ACTION_MOVE -> recognizer.move(ev.rawX, ev.rawY, ev.eventTime)
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPress)
                recognizer.up(ev.rawX, ev.rawY, ev.eventTime)
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPress)
                recognizer.cancel(ev.rawX, ev.rawY)
            }
            else -> return false
        }
        return true
    }

    fun cancelPending() {
        handler.removeCallbacks(longPress)
    }
}
