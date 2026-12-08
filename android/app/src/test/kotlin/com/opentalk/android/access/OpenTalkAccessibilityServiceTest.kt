package com.opentalk.android.access

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityRecord
import android.view.accessibility.AccessibilityWindowInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAccessibilityService

/** The service only translates events into [AccessibilityBridge] calls; this drives it with synthetic events. */
@RunWith(RobolectricTestRunner::class)
class OpenTalkAccessibilityServiceTest {
    private lateinit var service: OpenTalkAccessibilityService
    private lateinit var shadow: ShadowAccessibilityService

    @Before
    fun setUp() {
        AccessibilityBridge.resetForTest()
        service = Robolectric.buildService(OpenTalkAccessibilityService::class.java).create().get()
        service.onServiceConnected()
        shadow = shadowOf(service)
    }

    @After fun tearDown() = AccessibilityBridge.resetForTest()

    private fun window(id: Int, type: Int, active: Boolean = false): AccessibilityWindowInfo {
        val w = AccessibilityWindowInfo.obtain()
        shadowOf(w).setId(id)
        shadowOf(w).setType(type)
        shadowOf(w).setActive(active)
        return w
    }

    private fun event(type: Int, pkg: String?, windowId: Int, source: AccessibilityNodeInfo? = null): AccessibilityEvent {
        val e = AccessibilityEvent.obtain(type)
        e.packageName = pkg
        shadowOf(e as AccessibilityRecord).setWindowId(windowId)
        if (source != null) shadowOf(e as AccessibilityRecord).setSourceNode(source)
        return e
    }

    private fun node(pkg: String, editable: Boolean, password: Boolean = false, inputType: Int = 0): AccessibilityNodeInfo {
        val n = AccessibilityNodeInfo.obtain()
        n.packageName = pkg
        n.isEditable = editable
        n.isPassword = password
        n.inputType = inputType
        return n
    }

    @Test
    fun windowStateChangeSetsTheForegroundApp() {
        shadow.setWindows(listOf(window(1, AccessibilityWindowInfo.TYPE_APPLICATION, active = true)))
        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "com.chat", 1))
        assertEquals("com.chat", AccessibilityBridge.target.value?.packageName)
        assertFalse(AccessibilityBridge.target.value!!.hasEditable)
    }

    @Test
    fun ownSystemUiImeAndOverlayWindowsAreIgnored() {
        shadow.setWindows(
            listOf(
                window(1, AccessibilityWindowInfo.TYPE_APPLICATION, active = true),
                window(2, AccessibilityWindowInfo.TYPE_INPUT_METHOD),
                window(3, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY),
                window(4, AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER),
            ),
        )
        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "com.chat", 1))
        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "com.opentalk.android", 1))
        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "com.android.systemui", 1))
        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "com.keyboard.latin", 2))
        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "com.other", 3))
        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "com.splitter", 4))
        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, null, 1))
        assertEquals("com.chat", AccessibilityBridge.target.value?.packageName)
    }

    @Test
    fun focusOnAnEditableRecordsItAndItsWindow() {
        shadow.setWindows(listOf(window(5, AccessibilityWindowInfo.TYPE_APPLICATION, active = true)))
        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_VIEW_FOCUSED, "com.chat", 5, node("com.chat", editable = true)))
        val t = AccessibilityBridge.target.value!!
        assertEquals("com.chat", t.packageName)
        assertTrue(t.hasEditable)
        assertFalse(t.isSensitive)
        assertEquals(5, AccessibilityBridge.lastEditableWindowId())
    }

    @Test
    fun focusOnAPasswordFieldIsSensitiveByFlagAndByInputType() {
        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_VIEW_FOCUSED, "com.bank", 5, node("com.bank", editable = true, password = true)))
        assertTrue(AccessibilityBridge.target.value!!.isSensitive)
        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_VIEW_FOCUSED, "com.bank2", 6, node("com.bank2", editable = true, inputType = 0x81)))
        assertTrue(AccessibilityBridge.target.value!!.isSensitive)
    }

    @Test
    fun focusOnANonEditableClearsHasEditable() {
        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_VIEW_FOCUSED, "com.chat", 5, node("com.chat", editable = true)))
        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_VIEW_FOCUSED, "com.chat", 5, node("com.chat", editable = false)))
        assertFalse(AccessibilityBridge.target.value!!.hasEditable)
    }

    @Test
    fun focusEventsOfIgnoredPackagesOrWindowsChangeNothing() {
        shadow.setWindows(listOf(window(9, AccessibilityWindowInfo.TYPE_INPUT_METHOD)))
        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_VIEW_FOCUSED, "com.opentalk.android", 1, node("com.opentalk.android", true)))
        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_VIEW_FOCUSED, "com.keyboard", 9, node("com.keyboard", true)))
        assertNull(AccessibilityBridge.target.value)
    }

    @Test
    fun unrelatedAndNullEventsAreHarmless() {
        service.onAccessibilityEvent(null)
        service.onAccessibilityEvent(event(AccessibilityEvent.TYPE_VIEW_CLICKED, "com.chat", 1))
        assertNull(AccessibilityBridge.target.value)
    }

    @Test
    fun windowsChangedPicksUpAMissedForegroundChange() {
        val root = node("com.maps", editable = false)
        val active = window(11, AccessibilityWindowInfo.TYPE_APPLICATION, active = true)
        shadowOf(active).setRoot(root)
        shadow.setWindows(listOf(active))
        val e = event(AccessibilityEvent.TYPE_WINDOWS_CHANGED, null, -1)
        setWindowChanges(e, AccessibilityEvent.WINDOWS_CHANGE_ACTIVE)
        service.onAccessibilityEvent(e)
        assertEquals("com.maps", AccessibilityBridge.target.value?.packageName)
    }

    @Test
    fun windowsChangedWithoutAnActiveChangeIsIgnored() {
        val root = node("com.maps", editable = false)
        val active = window(11, AccessibilityWindowInfo.TYPE_APPLICATION, active = true)
        shadowOf(active).setRoot(root)
        shadow.setWindows(listOf(active))
        val e = event(AccessibilityEvent.TYPE_WINDOWS_CHANGED, null, -1)
        setWindowChanges(e, AccessibilityEvent.WINDOWS_CHANGE_ADDED)
        service.onAccessibilityEvent(e)
        assertNull(AccessibilityBridge.target.value)
    }
}

/** `AccessibilityEvent.setWindowChanges` is @hide. */
private fun setWindowChanges(e: AccessibilityEvent, changes: Int) {
    AccessibilityEvent::class.java.getMethod("setWindowChanges", Int::class.javaPrimitiveType).invoke(e, changes)
}
