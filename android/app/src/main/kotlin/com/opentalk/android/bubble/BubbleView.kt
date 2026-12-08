package com.opentalk.android.bubble

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.opentalk.android.R
import com.opentalk.android.model.DictationUiState
import com.opentalk.android.model.LevelSource
import com.opentalk.android.model.ToastKind
import com.opentalk.android.model.UiPhase
import kotlin.math.max

/** Where the frame ticks come from: the Choreographer, or a manual source in tests. */
interface FrameSource {
    fun post(callback: Choreographer.FrameCallback)
    fun remove(callback: Choreographer.FrameCallback)
}

object ChoreographerFrames : FrameSource {
    override fun post(callback: Choreographer.FrameCallback) = Choreographer.getInstance().postFrameCallback(callback)
    override fun remove(callback: Choreographer.FrameCallback) = Choreographer.getInstance().removeFrameCallback(callback)
}

/**
 * The Canvas-drawn overlay view (PLAN D1 / 7.3). It owns the [BubbleAnimator], draws through [BubbleRenderer], hit-tests
 * the parts and runs the frame loop. The window box is managed by [BubbleOverlay]; this view only knows the box origin
 * ([originX], [originY]) it is currently drawn at.
 *
 * Frame loop rules: no callbacks while IDLE and nothing moves; `Choreographer` frames while animating (16 ms), dropping to
 * a 66 ms timer after [QUIET_FRAMES] frames in which nothing visible changed; the toast hold uses a single delayed wake-up.
 * [onDraw] allocates nothing. (The window is hardware accelerated, where a dirty rect is ignored, so every frame redraws the view.)
 */
@SuppressLint("ViewConstructor") // created in code only, never inflated
class BubbleView(
    context: Context,
    private val handler: Handler = Handler(Looper.getMainLooper()),
    private val frames: FrameSource = ChoreographerFrames,
) : View(context) {
    interface Listener {
        fun onTap()
        fun onLongPress(rawX: Float, rawY: Float)
        fun onCancelTap()
        fun onToastTap(spec: ToastSpec)
        fun onToastExpired(id: Long)
        fun onDragStart(rawX: Float, rawY: Float)
        fun onDragMove(rawX: Float, rawY: Float)
        fun onDragEnd(rawX: Float, rawY: Float, cancelled: Boolean)

        /** Nothing moves any more: the overlay may shrink the window to the tight box. */
        fun onSettled()
    }

    var listener: Listener? = null
    var levelSource: LevelSource = LevelSource { 0f }
    var clock: () -> Double = { SystemClock.uptimeMillis().toDouble() }

    val animator = BubbleAnimator()
    val geometry = BubbleLayout.Geometry()

    /** Layout inputs: unit, side, anchor, screen. The animated fields are refreshed from the scene on every draw. */
    val placement = BubbleLayout.Params()
    val renderer = BubbleRenderer()
    internal val scene = BubbleScene()

    var theme: BubbleTheme = BubbleTheme.LIGHT
        set(value) {
            field = value
            invalidate()
        }
    var opacity = 1f
        set(value) {
            field = value.coerceIn(0.4f, 1f)
            invalidate()
        }

    /** Top-left of the window box the view is drawn in (screen px). */
    var originX = 0
        private set
    var originY = 0
        private set

    // Anchor-to-box offset, fixed when the box is placed ([setOrigin]); a drag derives the origin from the anchor with it.
    private var offsetX = 0f
    private var offsetY = 0f

    private var shownToastId: Long? = null
    private val density = context.resources.displayMetrics.density
    private val slop = max(ViewConfiguration.get(context).scaledTouchSlop.toFloat(), SLOP_DP * density)
    private val exclusionRect = Rect()
    private val exclusionList = listOf(exclusionRect)
    private val lastHeights = FloatArray(com.opentalk.android.bubble.anim.WaveformModel.BARS)
    private var quietFrames = 0
    private var loopRunning = false
    private var wakeAt = Double.NaN
    private var touchTarget = HIT_NONE
    private var attached = false

    private val frameCallback = Choreographer.FrameCallback { onFrame() }
    private val timerFrame = Runnable { onFrame() }
    private val wake = Runnable {
        wakeAt = Double.NaN
        onFrame()
    }

    private val drag = DragController(
        slop,
        ViewConfiguration.getLongPressTimeout().toLong(),
        handler,
        object : GestureRecognizer.Listener {
            override fun onTap() {
                performClick()
            }

            override fun onLongPress() {
                listener?.onLongPress(lastRawX, lastRawY)
            }

            override fun onDragStart(x: Float, y: Float) {
                listener?.onDragStart(x, y)
            }

            override fun onDragMove(x: Float, y: Float) {
                listener?.onDragMove(x, y)
            }

            override fun onDragEnd(x: Float, y: Float, cancelled: Boolean) {
                listener?.onDragEnd(x, y, cancelled)
            }
        },
    )
    private var lastRawX = 0f
    private var lastRawY = 0f

    init {
        isClickable = true
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = context.getString(R.string.bubble_cd_idle)
    }

    // --- configuration -------------------------------------------------------------------------------

    /** The unit (px per desktop logical px) and the screen the layout runs in. */
    fun setMetrics(unit: Float, screen: ScreenInfo) {
        placement.unit = unit
        placement.screenW = screen.width.toFloat()
        placement.screenH = screen.height.toFloat()
        placement.insetTop = screen.insetTop.toFloat()
        invalidate()
    }

    fun setSide(side: SnapMath.Edge) {
        placement.side = side
        invalidate()
    }

    fun setAnchor(x: Float, y: Float) {
        placement.anchorX = x
        placement.anchorY = y
        refreshExclusion()
        invalidate()
    }

    /** Draw relative to a window whose box starts at ([x], [y]); called from the window's layout callback. */
    fun setOrigin(x: Int, y: Int) {
        originX = x
        originY = y
        offsetX = placement.anchorX - x
        offsetY = placement.anchorY - y
        refreshExclusion()
        invalidate()
    }

    /**
     * Moves the anchor and the origin together (a drag): the picture inside the window does not change. The origin is
     * derived from the anchor and the fixed anchor-to-box offset on every move, so fractional deltas (touch coordinates,
     * the magnet, the snap spring) never accumulate rounding drift: the picture stays within half a pixel of its place
     * in the box instead of creeping towards the window edge and being clipped.
     */
    fun translateBy(dx: Float, dy: Float) {
        placement.anchorX += dx
        placement.anchorY += dy
        originX = Math.round(placement.anchorX - offsetX)
        originY = Math.round(placement.anchorY - offsetY)
        refreshExclusion()
    }

    /** Sets the foreground app's icon; a visible icon it replaces cross-fades (180 ms). */
    fun setAppIcon(icon: Bitmap?) {
        val old = renderer.icon
        renderer.previousIcon = old
        renderer.icon = icon
        if (old != null && icon != null && old !== icon) animator.setApp(animator.hasApp, true, clock())
        startLoop()
        invalidate()
    }

    private var specCache: ToastSpec? = null

    /** The capsule spec for [toast] (measured at the current unit; cached by id so the overlay and [applyState] agree). */
    fun toastSpecFor(toast: com.opentalk.android.model.Toast): ToastSpec {
        specCache?.let { if (it.id == toast.id) return it }
        val retry = (toast.kind as? ToastKind.Error)?.canRetry == true
        val maxW = placement.screenW / placement.unit - 2f * BubbleLayout.TOAST_MARGIN
        val spec = renderer.toastPainter.spec(toast.id, toast.kind is ToastKind.Error, toast.title, retry, toast.holdMs, maxW, placement.unit)
        specCache = spec
        return spec
    }

    /** Commits a new dictation state: animator targets, toast, content description. Animation starts from now. */
    fun applyState(ui: DictationUiState, showApp: Boolean, iconChanged: Boolean) {
        val now = clock()
        animator.setPhase(ui.phase, now)
        animator.setApp(showApp && ui.target != null, iconChanged, now)
        val toast = ui.toast
        if (toast != null) {
            if (shownToastId != toast.id) {
                shownToastId = toast.id
                animator.showToast(toastSpecFor(toast), now)
            }
        } else if (shownToastId != null) {
            shownToastId = null
            animator.tuckToast(now)
        }
        contentDescription = context.getString(
            when (ui.phase) {
                UiPhase.IDLE -> R.string.bubble_cd_idle
                UiPhase.PREPARING -> R.string.bubble_cd_preparing
                UiPhase.RECORDING -> R.string.bubble_cd_recording
                UiPhase.THINKING -> R.string.bubble_cd_thinking
            },
        )
        startLoop()
    }

    /** The toast was dismissed by a tap: tuck it and forget it. */
    fun tuckToast() {
        shownToastId = null
        animator.tuckToast(clock())
        startLoop()
    }

    // --- drawing -------------------------------------------------------------------------------------

    private fun prepare(t: Double) {
        animator.fill(scene, t)
        val p = placement
        p.compact = scene.compact
        p.cancelE = scene.cancelE
        p.bubbleT = scene.bubbleT
        p.toastE = scene.toastE
        p.toastW = scene.toast?.width ?: 0f
        BubbleLayout.compute(p, geometry)
    }

    override fun onDraw(canvas: Canvas) {
        prepare(clock())
        renderer.draw(canvas, geometry, scene, theme, placement.unit, opacity, originX.toFloat(), originY.toFloat())
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        prepare(clock())
        refreshExclusion()
    }

    /** `setSystemGestureExclusionRects` (API 29) after every layout and every move: the snapped bubble sits in the back-gesture zone. */
    fun refreshExclusion() {
        prepare(clock()) // the anchor or the origin just changed: the pill rect must be the one of the new position
        val p = geometry.pill
        exclusionRect.set(
            Math.round(p.l) - originX,
            Math.round(p.t) - originY,
            Math.round(p.r) - originX,
            Math.round(p.b) - originY,
        )
        systemGestureExclusionRects = exclusionList
    }

    /** Clears the exclusion while the window is hidden. */
    fun clearExclusion() {
        systemGestureExclusionRects = emptyList()
    }

    // --- frame loop ----------------------------------------------------------------------------------

    /** Makes sure frames (or the wake-up) are scheduled for the current animation state. */
    fun startLoop() {
        if (!attached) return
        val now = clock()
        if (animator.isAnimating(now) || animator.toastShowing(now)) {
            if (!loopRunning) {
                loopRunning = true
                quietFrames = 0
                frames.post(frameCallback)
            }
        } else {
            listener?.onSettled()
        }
        scheduleWake()
    }

    private fun scheduleWake() {
        val at = animator.nextWakeAt()
        if (at.isNaN()) {
            if (!wakeAt.isNaN()) handler.removeCallbacks(wake)
            wakeAt = Double.NaN
            return
        }
        if (at == wakeAt) return
        handler.removeCallbacks(wake)
        wakeAt = at
        handler.postDelayed(wake, max(0.0, at - clock()).toLong() + 1)
    }

    private fun stopLoop() {
        loopRunning = false
        frames.remove(frameCallback)
        handler.removeCallbacks(timerFrame)
        handler.removeCallbacks(wake)
        wakeAt = Double.NaN
    }

    /** One tick of the loop (also callable directly by tests with a fake [clock]). */
    fun onFrame() {
        loopRunning = false
        val now = clock()
        val expired = animator.tick(now, levelSource.current())
        if (expired) listener?.onToastExpired(animator.expiredToastId)
        prepare(now)
        val steady = scene.phase == UiPhase.RECORDING && !animator.isResizing(now) && scene.waveAlpha >= 0.999f &&
            scene.toast == null && scene.toastE <= 0.003f
        val changed = scene.heights.indices.any { scene.heights[it] != lastHeights[it] }
        scene.heights.copyInto(lastHeights)
        invalidate()
        quietFrames = if (steady && !changed) quietFrames + 1 else 0
        if (animator.isAnimating(now) || animator.toastShowing(now)) {
            loopRunning = true
            if (quietFrames >= QUIET_FRAMES) {
                handler.postDelayed(timerFrame, SLOW_TICK_MS)
            } else {
                frames.post(frameCallback)
            }
        } else {
            listener?.onSettled()
        }
        scheduleWake()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        startLoop()
    }

    override fun onDetachedFromWindow() {
        attached = false
        stopLoop()
        drag.cancelPending()
        super.onDetachedFromWindow()
    }

    // --- touch ---------------------------------------------------------------------------------------

    override fun performClick(): Boolean {
        super.performClick()
        listener?.onTap()
        return true
    }

    /** Which part a screen-space point lands on. */
    fun hit(sx: Float, sy: Float): Int {
        val g = geometry
        val pad = 4f * placement.unit
        if (scene.cancelE >= CANCEL_LIVE) {
            val dx = sx - g.cancelCx
            val dy = sy - g.cancelCy
            val r = g.cancelR + pad
            if (dx * dx + dy * dy <= r * r) return HIT_CANCEL
        }
        val toast = scene.toast
        if (toast != null && toast.isError && scene.toastE >= CANCEL_LIVE &&
            g.toast.l - pad <= sx && sx <= g.toast.r + pad && g.toast.t - pad <= sy && sy <= g.toast.b + pad
        ) {
            return HIT_TOAST
        }
        val p = g.pill
        if (sx >= p.l - pad && sx <= p.r + pad && sy >= p.t - pad && sy <= p.b + pad) return HIT_PILL
        return HIT_NONE
    }

    // The tap is recognised by [DragController]/[GestureRecognizer], whose onTap callback calls performClick().
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        lastRawX = ev.rawX
        lastRawY = ev.rawY
        val sx = ev.x + originX
        val sy = ev.y + originY
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchTarget = hit(sx, sy)
                when (touchTarget) {
                    HIT_PILL -> return drag.onTouchEvent(ev)
                    HIT_CANCEL -> {
                        scene.cancelPressed = true
                        invalidate()
                        return true
                    }
                    HIT_TOAST -> {
                        animator.setToastHeld(true, clock())
                        return true
                    }
                    else -> return false
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val target = touchTarget
                touchTarget = HIT_NONE
                when (target) {
                    HIT_PILL -> return drag.onTouchEvent(ev)
                    HIT_CANCEL -> {
                        scene.cancelPressed = false
                        invalidate()
                        if (ev.actionMasked == MotionEvent.ACTION_UP && hit(sx, sy) == HIT_CANCEL) listener?.onCancelTap()
                        return true
                    }
                    HIT_TOAST -> {
                        animator.setToastHeld(false, clock())
                        val spec = animator.currentToast
                        if (ev.actionMasked == MotionEvent.ACTION_UP && spec != null && hit(sx, sy) == HIT_TOAST) listener?.onToastTap(spec)
                        startLoop()
                        return true
                    }
                    else -> return false
                }
            }
            else -> return if (touchTarget == HIT_PILL) drag.onTouchEvent(ev) else touchTarget != HIT_NONE
        }
    }

    companion object {
        const val HIT_NONE = 0
        const val HIT_PILL = 1
        const val HIT_CANCEL = 2
        const val HIT_TOAST = 3

        /** The button / toast is tappable once it has emerged this far. */
        const val CANCEL_LIVE = 0.8f
        const val SLOP_DP = 5f
        const val QUIET_FRAMES = 8
        const val SLOW_TICK_MS = 66L
    }
}
