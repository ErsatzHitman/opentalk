package com.opentalk.android.bubble

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.opentalk.android.R
import com.opentalk.android.api.AppIconProvider
import com.opentalk.android.api.DictationController
import com.opentalk.android.model.DictationUiState
import com.opentalk.android.model.Input
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.ToastKind
import com.opentalk.android.model.UiPhase
import com.opentalk.android.util.Routes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** What the overlay asks of the service that owns it. */
interface OverlayActions {
    fun openRoute(route: String)

    /** The user dragged the bubble onto the X or chose Hide: persist `bubble.visible = false` and remove the window. */
    fun hideBubble()

    /** The finger left the bubble: persist the dock side and the vertical position (the only time they are written). */
    fun commitPosition(edge: SnapMath.Edge, yFraction: Float)

    /** An error toast was tapped. */
    fun onToast(toast: com.opentalk.android.model.Toast)
}

/**
 * Glue between the window, the view, the drag gestures, the quick menu and the dismiss target (PLAN 7). It owns the
 * window-size protocol: before a state that needs more room the window is grown and the state is applied from the layout
 * callback; after everything settled the window shrinks to the tight box; the window is never resized mid-animation.
 */
class BubbleOverlay(
    private val context: Context,
    private val windows: OverlayWindows,
    private val controller: DictationController,
    private val icons: AppIconProvider,
    private val scope: CoroutineScope,
    private val actions: OverlayActions,
    frames: FrameSource = ChoreographerFrames,
    private val view: BubbleView = BubbleView(context, frames = frames),
    private val window: BubbleWindow = BubbleWindow(windows),
) : BubbleView.Listener {
    private val density = context.resources.displayMetrics.density
    private val dismissTarget = DismissTarget(context, windows)
    private val menu = QuickMenu(context, windows)

    private var cfg = OtConfig()
    private var theme = BubbleTheme.LIGHT
    private var edge = SnapMath.Edge.RIGHT
    private var yFraction = 0.6f
    private var latest: DictationUiState? = null
    private var growing = false // a window resize is in flight: its callback re-applies [latest] (never blocks forever)
    private var dirty = false // [latest] has not been committed to the view yet
    private var relayoutPending = false // a size / rotation change arrived while the bubble was being dragged or snapping
    private var dragging = false
    private var dragAnchorX = 0f
    private var dragAnchorY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var snap: SpringAnimation? = null
    private var iconKey: String? = null
    private var screen = ScreenInfo(0, 0, 0, 0)

    val isShown: Boolean get() = window.isAttached

    /** The window type in use (0 while hidden). */
    val windowType: Int get() = window.type

    val contentView: BubbleView get() = view

    init {
        view.listener = this
        view.levelSource = controller.level
    }

    /** Applies the preferences (size, opacity, theme, app bubble). Safe before and after [show]. */
    fun configure(config: OtConfig, systemDark: Boolean) {
        val sizeChanged = config.bubble.sizeDp != cfg.bubble.sizeDp
        val appChanged = config.showAppBubble != cfg.showAppBubble
        cfg = config
        theme = BubbleTheme.resolve(config.theme, systemDark)
        view.theme = theme
        view.opacity = config.bubble.opacity
        if (!window.isAttached) return
        if (appChanged && latest != null) dirty = true
        if (busyMoving()) {
            if (sizeChanged) relayoutPending = true // applied when the snap ends
            return
        }
        if (sizeChanged) relayout()
        if (dirty && !growing) applyLatest()
    }

    fun onConfigurationChanged(newConfig: Configuration) {
        val dark = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        theme = BubbleTheme.resolve(cfg.theme, dark)
        view.theme = theme
        if (!window.isAttached) return
        // both are placed in absolute screen coordinates of the old geometry: they would sit off-screen after a rotation or fold
        menu.dismiss()
        dismissTarget.hide()
        if (busyMoving()) relayoutPending = true else relayout() // rotation, fold, density: re-apply the stored fraction
    }

    /** The finger is down or the release spring is running: the window is being moved and must not be resized. */
    private fun busyMoving(): Boolean = dragging || snap != null

    private fun unit(): Float = density * cfg.bubble.sizeDp.coerceIn(32, 64) / BubbleLayout.IDLE

    /** Adds the window at the stored position. False when no overlay host is available. */
    fun show(): Boolean {
        if (window.isAttached) return true
        growing = false
        val kind = windows.kind()
        if (kind == OverlayWindows.Kind.NONE) return false
        edge = SnapMath.Edge.fromWire(cfg.bubble.edge)
        yFraction = cfg.bubble.yFraction
        screen = windows.screen(kind)
        placeAnchor()
        val box = BubbleLayout.windowBox(view.placement, view.animator.want())
        view.setOrigin(box.left, box.top)
        view.setSide(edge)
        if (!window.attach(view, box)) return false
        latest?.let { applyLatest() }
        view.refreshExclusion()
        return true
    }

    /** Removes the window (the service stays alive). */
    fun hide() {
        menu.dismiss()
        dismissTarget.hide()
        snap?.cancel()
        snap = null
        view.clearExclusion()
        window.detach()
        growing = false
        dragging = false
        relayoutPending = false
    }

    fun destroy() {
        hide()
        view.listener = null
    }

    /** The accessibility host connected or disconnected: re-add the window with the new type at the same place. */
    fun onHostChanged() {
        if (!window.isAttached) return
        menu.dismiss()
        dismissTarget.hide()
        window.onHostChanged()
        // The window is gone (no host any more) or was re-added with its pending resize re-issued; either way a callback
        // that can no longer arrive must not leave the bubble frozen in its old phase.
        if (!window.isAttached) growing = false
    }

    private fun placeAnchor() {
        val u = unit()
        view.setMetrics(u, screen)
        BubbleLayout.anchorFor(edge, yFraction, u, density, screen.width.toFloat(), screen.height.toFloat(), screen.insetTop.toFloat(), screen.insetBottom.toFloat(), view.placement)
        view.setSide(edge)
        view.setAnchor(view.placement.anchorX, view.placement.anchorY)
    }

    /** Re-derives the anchor and the box from the stored edge / fraction (size, rotation, fold). No animation. */
    private fun relayout() {
        screen = window.screen()
        placeAnchor()
        val box = BubbleLayout.windowBox(view.placement, view.animator.want())
        resizeTo(box)
    }

    /**
     * Resizes the window and, once the new size is in place, moves the view origin and shows the newest state if it has not
     * been shown yet (re-growing when that state needs more room). A resize that replaces an earlier one drops the earlier
     * callback, so every caller goes through here and [growing] can never stay set.
     */
    private fun resizeTo(box: Box) {
        growing = true
        window.resize(box) { b ->
            growing = false
            view.setOrigin(b.left, b.top)
            if (dirty) applyLatest()
        }
    }

    // --- dictation state -----------------------------------------------------------------------------

    /** The controller's state changed. Grows the window first when the new state needs more room. */
    fun onState(ui: DictationUiState) {
        latest = ui
        dirty = true
        if (!window.isAttached || growing || busyMoving()) return // shown by the resize callback / when the snap ends
        applyLatest()
    }

    private fun showApp(): Boolean = cfg.showAppBubble

    private fun applyLatest() {
        val ui = latest ?: return
        val want = wantFor(ui, showApp(), ui.toast?.let { view.toastSpecFor(it).width } ?: 0f)
        val need = BubbleLayout.windowBox(view.placement, want)
        val grown = window.box.union(need)
        if (grown != window.box) {
            dirty = true
            resizeTo(grown)
        } else {
            commit(ui)
        }
    }

    private fun commit(ui: DictationUiState) {
        dirty = false
        // a Copied toast has nothing to tap: let touches through the grown window to the app the text was just put into
        window.setTouchable(ui.toast?.kind !is ToastKind.Copied)
        view.applyState(ui, showApp(), iconChanged = false)
        loadIcon(ui)
    }

    private fun loadIcon(ui: DictationUiState) {
        // Only a package whose icon was actually requested is remembered: while the app bubble is off nothing is loaded, so
        // turning it on later must load the icon of the current target instead of keeping the last one shown.
        val pkg = ui.target?.packageName.takeIf { showApp() }
        if (pkg == iconKey) return
        iconKey = pkg
        if (pkg == null) return // the last icon stays while the app bubble fades out
        val px = Math.ceil((BubbleRenderer.LOGO_SLOT * unit()).toDouble()).toInt().coerceAtLeast(1)
        scope.launch {
            val bmp: Bitmap? = icons.icon(pkg, px)
            if (iconKey == pkg) view.setAppIcon(bmp)
        }
    }

    override fun onSettled() {
        if (growing || busyMoving() || !window.isAttached || view.animator.toastShowing(view.clock())) return
        val tight = BubbleLayout.windowBox(view.placement, view.animator.want())
        if (tight != window.box) resizeTo(tight)
    }

    // --- gestures ------------------------------------------------------------------------------------

    override fun onTap() {
        controller.dispatch(Input.BubbleTap)
    }

    override fun onCancelTap() {
        controller.dispatch(Input.CancelTap)
    }

    override fun onToastTap(spec: ToastSpec) {
        val toast = latest?.toast?.takeIf { it.id == spec.id } ?: return
        view.tuckToast()
        actions.onToast(toast)
    }

    override fun onToastExpired(id: Long) {
        controller.dismissToast(id)
    }

    override fun onLongPress(rawX: Float, rawY: Float) {
        val busy = latest?.phase?.let { it != UiPhase.IDLE } == true
        val items = ArrayList<QuickMenu.Item>(4)
        items += QuickMenu.Item(R.string.bubble_menu_settings) { actions.openRoute(Routes.PREFS) }
        items += QuickMenu.Item(R.string.bubble_menu_history) { actions.openRoute(Routes.HISTORY) }
        if (busy) items += QuickMenu.Item(R.string.bubble_menu_cancel) { controller.dispatch(Input.CancelTap) }
        items += QuickMenu.Item(R.string.bubble_menu_hide) { actions.hideBubble() }
        val u = unit()
        menu.show(items, theme, view.placement.anchorX, view.placement.anchorY, BubbleLayout.IDLE * u / 2f, edge, windows.screen(window.kind), onClosed = {})
    }

    override fun onDragStart(rawX: Float, rawY: Float) {
        snap?.cancel()
        snap = null
        menu.dismiss()
        dragging = true
        lastRawX = rawX
        lastRawY = rawY
        dragAnchorX = view.placement.anchorX
        dragAnchorY = view.placement.anchorY
        dismissTarget.show(screen, theme)
    }

    override fun onDragMove(rawX: Float, rawY: Float) {
        if (!dragging) return
        val u = unit()
        val half = BubbleLayout.IDLE * u / 2f
        dragAnchorX += rawX - lastRawX
        dragAnchorY += rawY - lastRawY
        lastRawX = rawX
        lastRawY = rawY
        var x = dragAnchorX.coerceIn(half, screen.width - half)
        var y = dragAnchorY.coerceIn(screen.insetTop + half, (screen.height - screen.insetBottom - half).coerceAtLeast(screen.insetTop + half))
        if (dismissTarget.isShown) {
            val m = SnapMath.magnet(x, y, dismissTarget.centerX, dismissTarget.centerY, dismissTarget.magnetRadiusPx)
            x = m.x
            y = m.y
            dismissTarget.setMagnetized(SnapMath.dismissHit(x, y, dismissTarget.centerX, dismissTarget.centerY, dismissTarget.hitRadiusPx))
        }
        moveAnchorTo(x, y)
    }

    private fun moveAnchorTo(x: Float, y: Float) {
        view.translateBy(x - view.placement.anchorX, y - view.placement.anchorY)
        window.move(view.originX, view.originY)
        view.refreshExclusion() // the exclusion rect follows every move
    }

    override fun onDragEnd(rawX: Float, rawY: Float, cancelled: Boolean) {
        if (!dragging) return
        dragging = false
        val x = view.placement.anchorX
        val y = view.placement.anchorY
        val onTarget = !cancelled && dismissTarget.isShown && SnapMath.dismissHit(x, y, dismissTarget.centerX, dismissTarget.centerY, dismissTarget.hitRadiusPx)
        dismissTarget.hide()
        if (onTarget) {
            actions.hideBubble()
            return
        }
        val u = unit()
        val d = BubbleLayout.IDLE * u
        val newEdge = SnapMath.nearestEdge(x, screen.width.toFloat())
        val targetX = SnapMath.snappedX(newEdge, screen.width.toFloat(), d, BubbleLayout.EDGE_MARGIN_DP * density) + d / 2f
        val topY = SnapMath.clampY(y - d / 2f, d, screen.insetTop.toFloat(), screen.insetBottom.toFloat(), screen.height.toFloat())
        val targetY = topY + d / 2f
        yFraction = SnapMath.yToFraction(targetY, screen.insetTop.toFloat(), screen.insetBottom.toFloat(), screen.height.toFloat())
        actions.commitPosition(newEdge, yFraction) // persisted on release only
        animateSnap(x, y, targetX, targetY, newEdge)
    }

    private fun animateSnap(fromX: Float, fromY: Float, toX: Float, toY: Float, newEdge: SnapMath.Edge) {
        val spring = SpringAnimation(FloatValueHolder(0f)).apply {
            this.spring = SpringForce(1f).setDampingRatio(SNAP_DAMPING).setStiffness(SNAP_STIFFNESS)
            setMinimumVisibleChange(0.002f)
        }
        val u = unit()
        val half = BubbleLayout.IDLE * u / 2f
        spring.addUpdateListener { _, v, _ ->
            val x = (fromX + (toX - fromX) * v).coerceIn(half, screen.width - half) // always fully visible
            val y = fromY + (toY - fromY) * v
            moveAnchorTo(x, y)
        }
        spring.addEndListener { _, canceled, _, _ ->
            if (snap === spring) snap = null
            if (!canceled) {
                moveAnchorTo(toX, toY)
                edge = newEdge
                view.setSide(newEdge)
                if (relayoutPending) {
                    relayoutPending = false
                    relayout() // size / rotation changed during the drag: re-derive from the committed edge and fraction
                } else {
                    // the capsule hangs inward from the new side: refit the box (no animation can be running on a docked circle)
                    val tight = BubbleLayout.windowBox(view.placement, view.animator.want())
                    resizeTo(window.box.union(tight))
                }
                if (dirty && !growing) applyLatest()
                view.startLoop()
            }
        }
        snap = spring
        spring.start()
    }

    companion object {
        const val SNAP_DAMPING = 0.65f
        const val SNAP_STIFFNESS = 300f

        /** The room the window must hold for [ui] once it has settled (PLAN 7.1: grow before animating). */
        fun wantFor(ui: DictationUiState, showAppBubble: Boolean, toastWidth: Float): BubbleLayout.Want = BubbleLayout.Want(
            compact = if (ui.phase == UiPhase.RECORDING) 1f else 0f,
            cancel = ui.phase != UiPhase.IDLE,
            app = showAppBubble && ui.target != null && ui.phase != UiPhase.IDLE,
            toastW = toastWidth,
        )
    }
}
