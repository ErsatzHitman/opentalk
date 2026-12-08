package com.opentalk.android.access

import com.opentalk.android.model.TargetApp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AccessibilityBridgeTest {
    @Before fun setUp() = AccessibilityBridge.resetForTest()
    @After fun tearDown() = AccessibilityBridge.resetForTest()

    private fun newService() = Robolectric.buildService(OpenTalkAccessibilityService::class.java).create().get()

    @Test
    fun overlayHostHasNoContextUntilTheServiceConnects() {
        assertFalse(AccessibilityOverlayHost.connected.value)
        assertNull(AccessibilityOverlayHost.accessibilityContext())
        val service = newService()
        service.onServiceConnected()
        assertTrue(AccessibilityOverlayHost.connected.value)
        assertSame(service, AccessibilityOverlayHost.accessibilityContext())
    }

    @Test
    fun overlayHostContextIsNullAgainAfterUnbind() {
        val service = newService()
        service.onServiceConnected()
        service.onUnbind(null)
        assertFalse(AccessibilityOverlayHost.connected.value)
        assertNull(AccessibilityOverlayHost.accessibilityContext())
    }

    @Test
    fun destroyDetachesToo() {
        val service = newService()
        service.onServiceConnected()
        service.onDestroy()
        assertFalse(AccessibilityOverlayHost.connected.value)
        assertNull(AccessibilityOverlayHost.accessibilityContext())
    }

    @Test
    fun aStaleServiceCannotDetachTheNewOne() {
        val old = newService()
        old.onServiceConnected()
        val fresh = newService()
        fresh.onServiceConnected() // reconnect: a new instance
        old.onDestroy()
        assertTrue(AccessibilityBridge.connected.value)
        assertSame(fresh, AccessibilityBridge.service())
    }

    @Test
    fun everyConnectBumpsTheGeneration() {
        val g0 = AccessibilityBridge.connectionGeneration()
        newService().onServiceConnected()
        assertEquals(g0 + 1, AccessibilityBridge.connectionGeneration())
    }

    @Test
    fun trackerIsAViewOfTheBridge() {
        val tracker = AccessibilityTargetTracker()
        assertNull(tracker.snapshot())
        AccessibilityBridge.onInputFocus("com.chat", "Chat", 7, editable = true, sensitive = false)
        assertEquals(TargetApp("com.chat", "Chat", hasEditable = true, isSensitive = false), tracker.snapshot())
        assertEquals(tracker.snapshot(), tracker.target.value)
        assertEquals(7, AccessibilityBridge.lastEditableWindowId())
    }

    @Test
    fun ownPackageAndSystemUiNeverBecomeTheTarget() {
        val tracker = AccessibilityTargetTracker()
        AccessibilityBridge.onForegroundApp("com.opentalk.android", null)
        AccessibilityBridge.onForegroundApp("com.android.systemui", null)
        AccessibilityBridge.onInputFocus("com.opentalk.android", null, 1, editable = true, sensitive = false)
        AccessibilityBridge.onInputFocus("com.android.systemui", null, 2, editable = true, sensitive = false)
        assertNull(tracker.snapshot())
        assertEquals(AccessibilityBridge.NO_WINDOW, AccessibilityBridge.lastEditableWindowId())
        AccessibilityBridge.onForegroundApp("com.chat", "Chat")
        AccessibilityBridge.onForegroundApp("com.opentalk.android", null) // our own bubble/app does not replace the target
        assertEquals("com.chat", tracker.snapshot()?.packageName)
    }

    @Test
    fun foregroundChangeResetsEditableButSameAppKeepsIt() {
        AccessibilityBridge.onInputFocus("com.chat", "Chat", 3, editable = true, sensitive = false)
        AccessibilityBridge.onForegroundApp("com.chat", "Chat") // e.g. a dialog of the same app
        assertTrue(AccessibilityBridge.target.value!!.hasEditable)
        AccessibilityBridge.onForegroundApp("com.maps", "Maps")
        assertEquals(TargetApp("com.maps", "Maps", hasEditable = false, isSensitive = false), AccessibilityBridge.target.value)
    }

    @Test
    fun passwordFieldMarksTheTargetSensitiveButNonEditablesNever() {
        AccessibilityBridge.onInputFocus("com.bank", "Bank", 1, editable = true, sensitive = true)
        assertTrue(AccessibilityBridge.target.value!!.isSensitive)
        AccessibilityBridge.onInputFocus("com.bank", "Bank", 1, editable = false, sensitive = true)
        assertFalse(AccessibilityBridge.target.value!!.isSensitive)
        assertFalse(AccessibilityBridge.target.value!!.hasEditable)
    }

    @Test
    fun detachClearsTheTarget() {
        val service = newService()
        service.onServiceConnected()
        AccessibilityBridge.onInputFocus("com.chat", null, 3, editable = true, sensitive = false)
        service.onUnbind(null)
        assertNull(AccessibilityBridge.target.value)
        assertEquals(AccessibilityBridge.NO_WINDOW, AccessibilityBridge.lastEditableWindowId())
        assertNotNull(AccessibilityBridge.IGNORED_PACKAGES)
    }
}
