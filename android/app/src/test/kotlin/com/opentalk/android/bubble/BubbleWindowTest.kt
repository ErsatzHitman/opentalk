package com.opentalk.android.bubble

import android.content.Context
import android.view.View
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.opentalk.android.service.FakeWindowManager
import com.opentalk.android.testing.FakeOverlayHostProvider
import com.opentalk.android.util.Sdk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BubbleWindowTest {
    private lateinit var app: Context
    private lateinit var wm: FakeWindowManager
    private lateinit var host: FakeOverlayHostProvider
    private var canDraw = true

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        wm = FakeWindowManager(app.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
        host = FakeOverlayHostProvider(connected = false, context = app)
    }

    @After
    fun tearDown() {
        Sdk.supplier = { android.os.Build.VERSION.SDK_INT }
    }

    private fun windows() = OverlayWindows(app, host, canDrawOverlays = { canDraw }, windowManagerOf = { wm })

    private fun window() = BubbleWindow(windows())

    private val box = Box(100, 200, 160, 260)

    @Test
    fun theTypeFollowsTheHost() {
        val w = windows()
        assertEquals(OverlayWindows.Kind.APPLICATION, w.kind())
        assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, w.typeOf(OverlayWindows.Kind.APPLICATION))
        host.setConnected(true)
        assertEquals(OverlayWindows.Kind.ACCESSIBILITY, w.kind())
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, w.typeOf(OverlayWindows.Kind.ACCESSIBILITY))
        host.setConnected(false)
        canDraw = false
        assertEquals(OverlayWindows.Kind.NONE, w.kind())
    }

    @Test
    fun anAccessibilityHostWithoutAContextIsNoHost() {
        val noContext = FakeOverlayHostProvider(connected = true, context = null)
        canDraw = false
        assertEquals(OverlayWindows.Kind.NONE, OverlayWindows(app, noContext, { canDraw }, { wm }).kind())
    }

    @Test
    fun theWindowFlagsAreExactlyThoseOfPlan71() {
        val p = windows().params(OverlayWindows.Kind.APPLICATION)
        val expected = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        assertEquals(expected, p.flags)
        assertEquals(android.graphics.PixelFormat.TRANSLUCENT, p.format)
        assertEquals(android.view.Gravity.TOP or android.view.Gravity.START, p.gravity)
        assertEquals(1f, p.alpha, 0f)
        assertEquals(WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES, p.layoutInDisplayCutoutMode)
        assertFalse("the bubble must be touchable", (p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0)
    }

    @Test
    fun anApi30DeviceIgnoresInsetsThroughFitInsetsTypes() {
        Sdk.supplier = { 34 }
        assertEquals(0, windows().params(OverlayWindows.Kind.APPLICATION).fitInsetsTypes)
    }

    @Test
    fun anApi29DeviceNeverCallsApi30Methods() {
        Sdk.supplier = { 29 }
        val default = WindowManager.LayoutParams().fitInsetsTypes
        assertTrue("sanity: the default is not 0", default != 0)
        val ow = windows()
        assertEquals("setFitInsetsTypes is API 30", default, ow.params(OverlayWindows.Kind.APPLICATION).fitInsetsTypes)
        val s = ow.screen(OverlayWindows.Kind.APPLICATION)
        assertEquals("getMaximumWindowMetrics is API 30", 0, wm.maximumWindowMetricsCalls)
        assertTrue(s.width > 0 && s.height > 0)
        // and the window itself still works on that path
        val w = BubbleWindow(ow)
        assertTrue(w.attach(View(app), box))
        w.move(110, 210)
        w.detach()
        assertEquals(0, wm.maximumWindowMetricsCalls)
    }

    @Test
    fun anApi30DeviceReadsTheWindowMetrics() {
        Sdk.supplier = { 34 }
        val s = windows().screen(OverlayWindows.Kind.APPLICATION)
        assertEquals(1, wm.maximumWindowMetricsCalls)
        assertTrue(s.width > 0 && s.height > 0)
    }

    @Test
    fun attachAddsOnceAtTheBoxAndDetachRemoves() {
        val w = window()
        val v = View(app)
        assertTrue(w.attach(v, box))
        assertTrue(w.attach(v, box)) // idempotent
        assertEquals(1, wm.entries.size)
        val p = wm.entries.single().params
        assertEquals(100, p.x)
        assertEquals(200, p.y)
        assertEquals(60, p.width)
        assertEquals(60, p.height)
        assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, w.type)
        assertTrue(w.isAttached)
        w.detach()
        assertEquals(0, wm.entries.size)
        assertFalse(w.isAttached)
        assertEquals(0, w.type)
        w.detach() // harmless
    }

    @Test
    fun noHostNoWindow() {
        canDraw = false
        val w = window()
        assertFalse(w.attach(View(app), box))
        assertFalse(w.isAttached)
        assertEquals(0, wm.entries.size)
    }

    @Test
    fun moveUpdatesThePositionWithoutResizing() {
        val w = window()
        w.attach(View(app), box)
        w.move(120, 230)
        val p = wm.entries.single().params
        assertEquals(120, p.x)
        assertEquals(230, p.y)
        assertEquals(60, p.width)
        assertEquals(Box(120, 230, 180, 290), w.box)
        val updates = wm.log.count { it.startsWith("update") }
        w.move(120, 230)
        assertEquals("an unchanged position is not sent again", updates, wm.log.count { it.startsWith("update") })
    }

    @Test
    fun resizeCallsBackOnlyAfterTheLayoutPassAtTheNewSize() {
        val w = window()
        val v = View(app)
        w.attach(v, box)
        wm.layoutAll()
        var applied: Box? = null
        val bigger = Box(40, 200, 160, 260)
        w.resize(bigger) { applied = it }
        assertEquals("not before the system laid the window out", null, applied)
        assertEquals("the params already carry the new size", 120, wm.entries.single().params.width)
        wm.layoutAll()
        assertEquals(bigger, applied)
        assertEquals(bigger, w.box)
        applied = null
        wm.layoutAll()
        assertEquals("one shot", null, applied)
    }

    @Test
    fun aPositionOnlyResizeStillCallsBack() {
        val w = window()
        val v = View(app)
        w.attach(v, box)
        wm.layoutAll()
        var applied: Box? = null
        w.resize(Box(150, 250, 210, 310)) { applied = it }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(Box(150, 250, 210, 310), applied)
    }

    @Test
    fun aNewResizeReplacesAPendingOne() {
        val w = window()
        w.attach(View(app), box)
        wm.layoutAll()
        val calls = mutableListOf<String>()
        w.resize(Box(0, 0, 120, 60)) { calls += "first" }
        w.resize(Box(0, 0, 200, 60)) { calls += "second" }
        wm.layoutAll()
        assertEquals(listOf("second"), calls)
    }

    @Test
    fun resizeOnADetachedWindowDoesNothing() {
        val w = window()
        var called = false
        w.resize(box) { called = true }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(called)
    }

    @Test
    fun hostSwitchReAddsTheWindowWithTheNewTypeAtTheSameSpot() {
        val w = window()
        val v = View(app)
        w.attach(v, box)
        w.move(130, 240)
        assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, w.type)
        host.setConnected(true)
        assertTrue(w.onHostChanged())
        assertEquals(1, wm.entries.size)
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, w.type)
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, wm.entries.single().params.type)
        assertEquals(130, wm.entries.single().params.x)
        assertEquals(240, wm.entries.single().params.y)
        host.setConnected(false)
        assertTrue(w.onHostChanged())
        assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, w.type)
    }

    @Test
    fun aHostSwitchDuringAPendingResizeReissuesItsCallback() {
        val w = window()
        w.attach(View(app), box)
        wm.layoutAll()
        val bigger = Box(40, 200, 160, 260)
        val calls = mutableListOf<Box>()
        wm.autoLayout = false
        w.resize(bigger) { calls += it }
        host.setConnected(true)
        assertTrue(w.onHostChanged())
        wm.autoLayout = true
        wm.layoutAll()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("the lost callback runs once for the re-added window", listOf(bigger), calls)
        assertEquals(bigger, w.box)
    }

    @Test
    fun aHostChangeThatDoesNotChangeTheTypeLeavesTheWindowAlone() {
        val w = window()
        w.attach(View(app), box)
        val log = wm.log.size
        assertFalse(w.onHostChanged())
        assertEquals(log, wm.log.size)
    }

    @Test
    fun losingEveryHostRemovesTheWindow() {
        val w = window()
        w.attach(View(app), box)
        canDraw = false
        assertTrue(w.onHostChanged())
        assertFalse(w.isAttached)
        assertEquals(0, wm.entries.size)
    }

    private fun shadowOf(looper: android.os.Looper) = org.robolectric.Shadows.shadowOf(looper)
}
