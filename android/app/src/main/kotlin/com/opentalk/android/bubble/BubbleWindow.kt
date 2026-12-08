package com.opentalk.android.bubble

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import androidx.annotation.ChecksSdkIntAtLeast
import com.opentalk.android.api.OverlayHostProvider
import com.opentalk.android.util.OtLog
import com.opentalk.android.util.Sdk

/** The screen the overlay lives on, in px. */
class ScreenInfo(val width: Int, val height: Int, val insetTop: Int, val insetBottom: Int)

/**
 * Chooses the overlay window host (PLAN D2 / 7.1): `TYPE_ACCESSIBILITY_OVERLAY` through the connected accessibility service
 * when [OverlayHostProvider.connected], else `TYPE_APPLICATION_OVERLAY` through the application context when the user
 * granted "display over other apps", else no window. Shared by the bubble, the dismiss target and the quick menu.
 */
class OverlayWindows(
    private val appContext: Context,
    private val host: OverlayHostProvider,
    private val canDrawOverlays: () -> Boolean = { Settings.canDrawOverlays(appContext) },
    private val windowManagerOf: (Context) -> WindowManager = { it.getSystemService(Context.WINDOW_SERVICE) as WindowManager },
) {
    enum class Kind { ACCESSIBILITY, APPLICATION, NONE }

    fun kind(): Kind = when {
        host.connected.value && host.accessibilityContext() != null -> Kind.ACCESSIBILITY
        canDrawOverlays() -> Kind.APPLICATION
        else -> Kind.NONE
    }

    /** Whether the user granted "display over other apps": the exemption that lets a service start an activity from the background. */
    fun canDraw(): Boolean = canDrawOverlays()

    /**
     * Whether the process may start an activity while no activity of it is visible: the overlay permission, or a
     * connected accessibility service (a service the system binds is on the background-start exemption list). Starts
     * stay inside try/catch with a fallback: this needs confirming on a device (spike S1).
     */
    fun canStartActivitiesFromBackground(): Boolean = canDrawOverlays() || kind() == Kind.ACCESSIBILITY

    fun typeOf(kind: Kind): Int = when (kind) {
        Kind.ACCESSIBILITY -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        Kind.APPLICATION -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        Kind.NONE -> error("no overlay host")
    }

    fun windowManager(kind: Kind): WindowManager? = when (kind) {
        Kind.ACCESSIBILITY -> host.accessibilityContext()?.let(windowManagerOf)
        Kind.APPLICATION -> windowManagerOf(appContext)
        Kind.NONE -> null
    }

    /** The window flags of PLAN 7.1 plus [extraFlags] (the quick menu adds `FLAG_WATCH_OUTSIDE_TOUCH`). */
    fun params(kind: Kind, extraFlags: Int = 0, notTouchable: Boolean = false): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
            extraFlags
        if (notTouchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            typeOf(kind),
            flags,
            PixelFormat.TRANSLUCENT,
        )
        p.gravity = Gravity.TOP or Gravity.START
        p.alpha = 1f // user opacity is paint alpha: an alpha below 1 on an overlay window would be dropped by the untrusted-touch rule
        p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES // API 28; ALWAYS is API 30
        if (atLeastR()) applyR(p)
        p.title = TITLE
        return p
    }

    /** The screen size and the status / navigation bar insets for [kind]. */
    fun screen(kind: Kind): ScreenInfo {
        val wm = windowManager(kind)
        val ctx = if (kind == Kind.ACCESSIBILITY) host.accessibilityContext() ?: appContext else appContext
        if (wm != null && atLeastR()) return screenR(wm)
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getRealMetrics(dm)
        val res = ctx.resources
        return ScreenInfo(dm.widthPixels, dm.heightPixels, dimenPx(res, "status_bar_height"), dimenPx(res, "navigation_bar_height"))
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun applyR(p: WindowManager.LayoutParams) {
        p.setFitInsetsTypes(0) // the flags above already ignore insets; on API 29 they do so without this call
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun screenR(wm: WindowManager): ScreenInfo {
        val m = wm.maximumWindowMetrics
        val b = m.bounds
        val ins = m.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        return ScreenInfo(b.width(), b.height(), ins.top, ins.bottom)
    }

    // The system bar sizes are only exposed as framework dimen resources (pre-API 30 path; API 30+ uses the window insets).
    @SuppressLint("DiscouragedApi")
    private fun dimenPx(res: android.content.res.Resources, name: String): Int {
        val id = res.getIdentifier(name, "dimen", "android")
        return if (id > 0) res.getDimensionPixelSize(id) else 0
    }

    companion object {
        const val TITLE = "OpenTalk"

        /** Lint-visible API 30 check on top of the [Sdk] seam (tests run the API 29 path with `Sdk.supplier = { 29 }`). */
        @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.R)
        fun atLeastR(): Boolean = Sdk.int >= Build.VERSION_CODES.R
    }
}

/**
 * The bubble's window (PLAN 7.1): added with the flags of 7.1, moved by `updateViewLayout` while dragging, resized by
 * [resize] with the resize-then-callback protocol (an `updateViewLayout` takes effect one frame late, so the callback
 * fires from the content view's next layout pass), re-added at the same coordinates when the host type changes.
 */
class BubbleWindow(private val windows: OverlayWindows) {
    private var view: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var manager: WindowManager? = null
    private var attachedKind = OverlayWindows.Kind.NONE
    private var pending: View.OnLayoutChangeListener? = null
    private var pendingApplied: ((Box) -> Unit)? = null
    private var pendingBox: Box? = null

    /**
     * False while the window covers more than the bubble for a toast nobody can tap (Copied): Android hands every touch
     * inside the window bounds to the window even when the view returns false, so the transparent area would block the
     * app underneath. Kept across a host change.
     */
    private var touchable = true

    /** The box the window currently occupies (screen px). */
    var box: Box = Box(0, 0, 0, 0)
        private set

    val isAttached: Boolean get() = view != null

    /** The window type in use, or 0 while detached. */
    val type: Int get() = params?.type ?: 0

    val kind: OverlayWindows.Kind get() = attachedKind

    /** Adds [v] with [initial] as its box. False when no host is available or the system refused. */
    fun attach(v: View, initial: Box): Boolean {
        if (view != null) return true
        val kind = windows.kind()
        if (kind == OverlayWindows.Kind.NONE) return false
        val p = windows.params(kind, notTouchable = !touchable)
        p.x = initial.left
        p.y = initial.top
        p.width = initial.width
        p.height = initial.height
        if (!add(kind, v, p)) return false
        box = initial
        return true
    }

    private fun add(kind: OverlayWindows.Kind, v: View, p: WindowManager.LayoutParams): Boolean {
        val wm = windows.windowManager(kind) ?: return false
        return try {
            wm.addView(v, p)
            view = v
            params = p
            manager = wm
            attachedKind = kind
            true
        } catch (e: RuntimeException) {
            // BadTokenException (permission revoked), SecurityException, IllegalStateException (already attached)
            OtLog.w(TAG, "overlay window refused", e)
            false
        }
    }

    fun detach() {
        val v = view ?: return
        pending?.let { v.removeOnLayoutChangeListener(it) }
        pending = null
        pendingApplied = null
        pendingBox = null
        try {
            manager?.removeViewImmediate(v)
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "overlay window already gone", e)
        }
        view = null
        params = null
        manager = null
        attachedKind = OverlayWindows.Kind.NONE
    }

    /** Makes the whole window touchable (true) or lets every touch pass through to the app underneath (false). */
    fun setTouchable(value: Boolean) {
        if (touchable == value) return
        touchable = value
        val v = view ?: return
        val p = params ?: return
        p.flags = if (value) {
            p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        update(v, p)
    }

    /** Moves the window to [left], [top] (screen px) without changing its size. */
    fun move(left: Int, top: Int) {
        val v = view ?: return
        val p = params ?: return
        if (p.x == left && p.y == top) return
        p.x = left
        p.y = top
        box = Box(left, top, left + box.width, top + box.height)
        update(v, p)
    }

    /**
     * Resizes (and moves) the window to [newBox]. [applied] runs once the content view has gone through the layout pass at
     * the new size, so the caller can start animating inside it. A resize requested before the previous one landed
     * replaces it (the earlier callback never runs).
     */
    fun resize(newBox: Box, applied: (Box) -> Unit) {
        val v = view ?: return
        val p = params ?: return
        pending?.let { v.removeOnLayoutChangeListener(it) }
        pending = null
        pendingApplied = null
        pendingBox = null
        val sameSize = newBox.width == box.width && newBox.height == box.height
        p.x = newBox.left
        p.y = newBox.top
        p.width = newBox.width
        p.height = newBox.height
        if (sameSize) {
            // no layout pass will report a position-only change: run after the system took the new position
            box = newBox
            update(v, p)
            Handler(Looper.getMainLooper()).post { if (view === v) applied(newBox) }
            return
        }
        val listener = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(view: View, l: Int, t: Int, r: Int, b: Int, oldL: Int, oldT: Int, oldR: Int, oldB: Int) {
                if (r - l != newBox.width || b - t != newBox.height) return
                view.removeOnLayoutChangeListener(this)
                if (pending === this) {
                    pending = null
                    pendingApplied = null
                    pendingBox = null
                }
                box = newBox
                applied(newBox)
            }
        }
        pending = listener
        pendingApplied = applied
        pendingBox = newBox
        v.addOnLayoutChangeListener(listener)
        update(v, p)
    }

    /**
     * Called when the host provider connects or disconnects: when the desirable window type changed the window is removed
     * and re-added at the same coordinates with no animation. Returns true when the window was re-added or removed.
     */
    fun onHostChanged(): Boolean {
        val v = view ?: return false
        val p = params ?: return false
        val kind = windows.kind()
        if (kind == attachedKind) return false
        // A resize that was waiting for its layout pass (its listener dies with the old window): the re-added window is
        // created at the new size, so its callback is re-issued below instead of being lost.
        val lostApplied = pendingApplied
        val lostBox = pendingBox
        pending?.let { v.removeOnLayoutChangeListener(it) }
        pending = null
        pendingApplied = null
        pendingBox = null
        try {
            manager?.removeViewImmediate(v)
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "overlay window already gone", e)
        }
        view = null
        manager = null
        attachedKind = OverlayWindows.Kind.NONE
        if (kind == OverlayWindows.Kind.NONE) {
            params = null
            return true
        }
        val np = windows.params(kind, notTouchable = !touchable)
        np.x = p.x
        np.y = p.y
        np.width = p.width
        np.height = p.height
        if (!add(kind, v, np)) {
            params = null
        } else if (lostApplied != null && lostBox != null) {
            box = lostBox
            Handler(Looper.getMainLooper()).post { if (view === v) lostApplied(lostBox) }
        }
        return true
    }

    /** Screen size and insets for the window's host (the application one while detached). */
    fun screen(): ScreenInfo {
        val kind = if (attachedKind != OverlayWindows.Kind.NONE) attachedKind else windows.kind()
        return windows.screen(kind)
    }

    private fun update(v: View, p: WindowManager.LayoutParams) {
        try {
            manager?.updateViewLayout(v, p)
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "overlay window update refused", e)
        }
    }

    private companion object {
        const val TAG = "BubbleWindow"
    }
}
