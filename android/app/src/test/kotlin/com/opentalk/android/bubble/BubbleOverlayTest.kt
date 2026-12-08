package com.opentalk.android.bubble

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.opentalk.android.model.DictationUiState
import com.opentalk.android.model.Input
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.UiPhase
import com.opentalk.android.service.TestBubbleDeps
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class BubbleOverlayTest {
    private class Recorder : OverlayActions {
        val routes = mutableListOf<String>()
        var hidden = 0
        val commits = mutableListOf<Pair<SnapMath.Edge, Float>>()
        val toasts = mutableListOf<com.opentalk.android.model.Toast>()
        override fun openRoute(route: String) { routes += route }
        override fun hideBubble() { hidden++ }
        override fun commitPosition(edge: SnapMath.Edge, yFraction: Float) { commits += edge to yFraction }
        override fun onToast(toast: com.opentalk.android.model.Toast) { toasts += toast }
    }

    private lateinit var app: Application
    private lateinit var deps: TestBubbleDeps
    private lateinit var actions: Recorder
    private lateinit var overlay: BubbleOverlay

    @Before
    fun setUp() {
        resetSpringHandler()
        app = ApplicationProvider.getApplicationContext()
        deps = TestBubbleDeps(app)
        actions = Recorder()
        overlay = BubbleOverlay(app, deps.overlayWindows(app), deps.fakeController, deps.icons, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), actions, deps.frames)
        overlay.configure(OtConfig(), systemDark = false)
    }

    @After
    fun tearDown() {
        overlay.destroy()
    }

    /** The spring animation handler is a thread-local singleton that keeps a frame callback posted to the previous test's choreographer. */
    private fun resetSpringHandler() {
        val f = androidx.dynamicanimation.animation.AnimationHandler::class.java.getDeclaredField("sAnimatorHandler")
        f.isAccessible = true
        (f.get(null) as ThreadLocal<*>).remove()
    }

    private fun bubbleWindow() = deps.wm.entries.single { it.view is BubbleView }

    /** Advances the clock and runs a frame every 16 ms, the way the display would. */
    private fun runFrames(ms: Long) {
        var t = 0L
        while (t < ms) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            deps.manualFrames.runFrame()
            t += 16
        }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Runs the layout passes the system would run, until the window size protocol has nothing left in flight. */
    private fun settleLayout() = repeat(4) {
        deps.wm.layoutAll()
        idle()
    }

    @Test
    fun showAddsOneWindowAndHideRemovesIt() {
        assertTrue(overlay.show())
        assertTrue(overlay.show())
        assertEquals(1, deps.wm.entries.size)
        assertTrue(overlay.isShown)
        overlay.hide()
        assertEquals(0, deps.wm.entries.size)
        assertFalse(overlay.isShown)
    }

    @Test
    fun showFailsQuietlyWithoutAHost() {
        deps.canDraw = false
        assertFalse(overlay.show())
        assertEquals(0, deps.wm.entries.size)
    }

    @Test
    fun theDockedBubbleExcludesItselfFromTheBackGesture() {
        overlay.show()
        val rects = overlay.contentView.systemGestureExclusionRects
        assertEquals(1, rects.size)
        assertEquals("the idle circle (40 dp at density 1)", 40, rects[0].width())
        assertEquals(40, rects[0].height())
    }

    @Test
    fun noTimersAreScheduledWhileIdle() {
        overlay.show()
        deps.fakeController.uiState.value = DictationUiState(phase = UiPhase.IDLE)
        overlay.onState(DictationUiState(phase = UiPhase.IDLE))
        idle()
        assertEquals("nothing is posted for an idle, settled bubble", Duration.ZERO, shadowOf(Looper.getMainLooper()).nextScheduledTaskTime)
        assertEquals("no frame callback while idle", 0, deps.manualFrames.posted)
        assertEquals(null, deps.manualFrames.pending)
    }

    @Test
    fun recordingGrowsTheWindowBeforeAnimatingThenShrinksBack() {
        overlay.show()
        val idleW = bubbleWindow().params.width
        overlay.onState(DictationUiState(phase = UiPhase.RECORDING))
        idle()
        val recW = bubbleWindow().params.width
        assertTrue("room for the capsule, the cancel button and the margins", recW > idleW + 80)
        assertEquals(UiPhase.RECORDING, overlay.contentView.animator.phase)
        overlay.onState(DictationUiState(phase = UiPhase.IDLE))
        idle()
        runFrames(3000)
        assertEquals("the window shrinks to the tight box once settled", idleW, bubbleWindow().params.width)
    }

    @Test
    fun dragMovesTheWindowAndRefreshesTheExclusionOnEveryMove() {
        overlay.show()
        val view = overlay.contentView
        val x0 = view.placement.anchorX
        val y0 = view.placement.anchorY
        overlay.onDragStart(x0, y0)
        var lastX = bubbleWindow().params.x
        for (step in 1..5) {
            overlay.onDragMove(x0 - 20f * step, y0 - 12f * step)
            val p = bubbleWindow().params
            assertTrue("the window follows the finger", p.x < lastX)
            lastX = p.x
            val r = view.systemGestureExclusionRects.single()
            assertEquals("the exclusion stays on the circle: window origin + rect = circle", Math.round(view.geometry.pill.l) - view.originX, r.left)
            assertEquals(Math.round(view.geometry.pill.t) - view.originY, r.top)
            assertEquals(40, r.width())
        }
        assertEquals("the anchor moved with the finger", x0 - 100f, view.placement.anchorX, 0.5f)
        assertEquals(y0 - 60f, view.placement.anchorY, 0.5f)
    }

    @Test
    fun aSlowFractionalDragNeverDriftsThePictureInsideItsWindow() {
        overlay.show()
        val view = overlay.contentView
        val x0 = view.placement.anchorX
        val y0 = view.placement.anchorY
        val inBoxX = view.placement.anchorX - view.originX
        val inBoxY = view.placement.anchorY - view.originY
        overlay.onDragStart(x0, y0)
        // 0.3 px per event: a rounded delta is 0 on every event, so the window used to stay put while the anchor moved on
        for (step in 1..200) overlay.onDragMove(x0 - 0.3f * step, y0 - 0.4f * step)
        assertEquals(x0 - 60f, view.placement.anchorX, 0.5f)
        assertEquals("the picture keeps its place in the window (within the rounding of the window position)",
            inBoxX, view.placement.anchorX - view.originX, 0.51f)
        assertEquals(inBoxY, view.placement.anchorY - view.originY, 0.51f)
        assertEquals(view.originX, bubbleWindow().params.x)
    }

    @Test
    fun thePositionIsPersistedOnReleaseOnlyAndSnapsToTheNearestEdge() {
        overlay.show()
        val view = overlay.contentView
        overlay.onDragStart(view.placement.anchorX, view.placement.anchorY)
        for (i in 1..8) overlay.onDragMove(view.placement.anchorX - 25f, view.placement.anchorY)
        assertEquals("nothing is written while dragging", 0, actions.commits.size)
        overlay.onDragEnd(0f, 0f, cancelled = false)
        assertEquals(1, actions.commits.size)
        assertEquals(SnapMath.Edge.LEFT, actions.commits[0].first)
        assertTrue(actions.commits[0].second in 0f..1f)
        assertEquals(0, actions.hidden)
    }

    @Test
    fun aCancelledDragStillSnapsButNeverHides() {
        overlay.show()
        val view = overlay.contentView
        overlay.onDragStart(view.placement.anchorX, view.placement.anchorY)
        overlay.onDragMove(view.placement.anchorX + 5f, view.placement.anchorY)
        overlay.onDragEnd(0f, 0f, cancelled = true)
        assertEquals(0, actions.hidden)
        assertEquals(1, actions.commits.size)
    }


    private fun errorToast(id: Long = 7L) = com.opentalk.android.model.Toast(
        id, com.opentalk.android.model.ToastKind.Error(canRetry = false), "Open OpenTalk to enable the microphone", null, 4000L,
    )

    @Test
    fun aToastThatArrivesWhileTheWindowGrowsGetsItsOwnRoom() {
        overlay.show()
        deps.wm.autoLayout = false // the system lays the window out one frame after the update
        overlay.onState(DictationUiState(phase = UiPhase.PREPARING)) // starts a grow
        val ui = DictationUiState(phase = UiPhase.PREPARING, toast = errorToast()) // arrives before the layout callback
        overlay.onState(ui)
        settleLayout()
        val view = overlay.contentView
        val need = BubbleLayout.windowBox(view.placement, BubbleOverlay.wantFor(ui, false, view.toastSpecFor(ui.toast!!).width))
        val p = bubbleWindow().params
        assertTrue("room above the pill for the toast", p.y <= need.top && p.y + p.height >= need.top + need.height)
        assertTrue(p.x <= need.left && p.x + p.width >= need.left + need.width)
        assertTrue("the toast is on screen", view.animator.toastShowing(view.clock()))
    }

    @Test
    fun aCopiedToastLetsTouchesThroughTheGrownWindowAndAnErrorToastDoesNot() {
        overlay.show()
        val notTouchable = android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        assertEquals("the idle bubble is touchable", 0, bubbleWindow().params.flags and notTouchable)
        val copied = com.opentalk.android.model.Toast(1L, com.opentalk.android.model.ToastKind.Copied, "Copied", null, 1600L)
        overlay.onState(DictationUiState(phase = UiPhase.IDLE, toast = copied))
        settleLayout()
        assertTrue("a Copied toast has nothing to tap", (bubbleWindow().params.flags and notTouchable) != 0)
        overlay.onState(DictationUiState(phase = UiPhase.IDLE, toast = errorToast()))
        settleLayout()
        assertEquals("an error toast is tappable", 0, bubbleWindow().params.flags and notTouchable)
        overlay.onState(DictationUiState(phase = UiPhase.IDLE, toast = copied))
        settleLayout()
        overlay.onState(DictationUiState(phase = UiPhase.IDLE))
        settleLayout()
        assertEquals("touchable again once the toast is gone", 0, bubbleWindow().params.flags and notTouchable)
    }

    @Test
    fun aRelayoutDuringAGrowNeverLeavesTheOverlayDeaf() {
        overlay.show()
        deps.wm.autoLayout = false
        overlay.onState(DictationUiState(phase = UiPhase.RECORDING)) // grow in flight
        val night = android.content.res.Configuration(app.resources.configuration).apply {
            uiMode = (uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
        overlay.onConfigurationChanged(night) // replaces the grow's resize: its callback is dropped
        settleLayout()
        assertEquals("the pending state is applied by the relayout callback", UiPhase.RECORDING, overlay.contentView.animator.phase)
        overlay.onState(DictationUiState(phase = UiPhase.THINKING))
        settleLayout()
        assertEquals("later states are not ignored", UiPhase.THINKING, overlay.contentView.animator.phase)
    }

    @Test
    fun aHostChangeDuringAGrowNeverFreezesTheBubbleInItsOldPhase() {
        overlay.show()
        deps.wm.autoLayout = false
        overlay.onState(DictationUiState(phase = UiPhase.RECORDING)) // grow in flight
        deps.fakeHost.setConnected(true)
        overlay.onHostChanged()
        deps.wm.autoLayout = true
        settleLayout()
        assertEquals(UiPhase.RECORDING, overlay.contentView.animator.phase)
        overlay.onState(DictationUiState(phase = UiPhase.IDLE))
        settleLayout()
        assertEquals("later states are not ignored", UiPhase.IDLE, overlay.contentView.animator.phase)
    }

    @Test
    fun losingTheHostDuringAGrowDoesNotLeaveTheNextShowFrozen() {
        overlay.show()
        deps.wm.autoLayout = false
        overlay.onState(DictationUiState(phase = UiPhase.RECORDING))
        overlay.hide()
        deps.wm.autoLayout = true
        assertTrue(overlay.show())
        settleLayout()
        overlay.onState(DictationUiState(phase = UiPhase.THINKING))
        settleLayout()
        assertEquals(UiPhase.THINKING, overlay.contentView.animator.phase)
    }

    @Test
    fun stateChangesDuringADragAreShownOnceTheBubbleSettles() {
        overlay.show()
        val view = overlay.contentView
        overlay.onDragStart(view.placement.anchorX, view.placement.anchorY)
        overlay.onDragMove(view.placement.anchorX - 10f, view.placement.anchorY)
        overlay.onState(DictationUiState(phase = UiPhase.RECORDING, toast = errorToast()))
        assertEquals("nothing is applied under the finger", UiPhase.IDLE, view.animator.phase)
        overlay.onDragEnd(0f, 0f, cancelled = false)
        idle()
        var waited = 0
        while (view.animator.phase != UiPhase.RECORDING && waited < 6000) {
            runFrames(16)
            waited += 16
        }
        assertEquals(UiPhase.RECORDING, view.animator.phase)
        assertTrue("the toast reaches the animator, so it can expire", view.animator.toastShowing(view.clock()))
    }

    @Test
    fun tapsReachTheController() {
        overlay.show()
        overlay.onTap()
        overlay.onCancelTap()
        assertEquals(listOf<Input>(Input.BubbleTap, Input.CancelTap), deps.fakeController.inputs)
    }

    @Test
    fun anExpiredToastIsDismissedInTheController() {
        overlay.onToastExpired(42L)
        assertEquals(listOf(42L), deps.fakeController.dismissed)
    }

    @Test
    fun theLongPressMenuOpensInItsOwnWindowAndAnItemRunsItsAction() {
        overlay.show()
        overlay.onLongPress(100f, 100f)
        assertEquals("the bubble and the menu", 2, deps.wm.entries.size)
        val menu = deps.wm.entries.map { it.view }.first { it !== overlay.contentView }
        assertNotNull(menu)
        val tv = findText(menu as android.view.ViewGroup, app.getString(com.opentalk.android.R.string.bubble_menu_settings))
        assertNotNull(tv)
        tv!!.performClick()
        assertEquals(listOf(com.opentalk.android.util.Routes.PREFS), actions.routes)
        assertEquals("the menu closes with the choice", 1, deps.wm.entries.size)
    }

    @Test
    fun cancelAppearsInTheMenuOnlyWhileBusy() {
        overlay.show()
        overlay.onLongPress(100f, 100f)
        val idleMenu = deps.wm.entries.map { it.view }.first { it !== overlay.contentView } as android.view.ViewGroup
        assertEquals(null, findText(idleMenu, app.getString(com.opentalk.android.R.string.bubble_menu_cancel)))
        overlay.onState(DictationUiState(phase = UiPhase.RECORDING))
        idle()
        overlay.onLongPress(100f, 100f)
        val busyMenu = deps.wm.entries.map { it.view }.first { it !== overlay.contentView } as android.view.ViewGroup
        assertNotNull(findText(busyMenu, app.getString(com.opentalk.android.R.string.bubble_menu_cancel)))
    }

    @Test
    fun hostChangeKeepsTheSingleWindow() {
        overlay.show()
        deps.fakeHost.setConnected(true)
        overlay.onHostChanged()
        assertEquals(1, deps.wm.entries.size)
        assertEquals(android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, overlay.windowType)
    }

    private fun findText(root: android.view.ViewGroup, text: String): android.widget.TextView? {
        for (i in 0 until root.childCount) {
            val c = root.getChildAt(i)
            if (c is android.widget.TextView && c.text.toString() == text) return c
            if (c is android.view.ViewGroup) findText(c, text)?.let { return it }
        }
        return null
    }
}
