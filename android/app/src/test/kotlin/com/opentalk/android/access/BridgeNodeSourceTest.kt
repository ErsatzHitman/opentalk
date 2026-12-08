package com.opentalk.android.access

import android.view.accessibility.AccessibilityNodeInfo
import com.opentalk.android.model.CopyReason
import com.opentalk.android.model.InsertOptions
import com.opentalk.android.model.InsertResult
import com.opentalk.android.testing.FakeClipboardWriter
import kotlinx.coroutines.test.runTest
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

/** The real wiring (default constructor arguments) against the bridge, without a focused node. */
@RunWith(RobolectricTestRunner::class)
class BridgeNodeSourceTest {
    @Before fun setUp() = AccessibilityBridge.resetForTest()
    @After fun tearDown() = AccessibilityBridge.resetForTest()

    private val opts = InsertOptions(smartSpacing = true, keepInClipboard = false, target = null)

    @Test
    fun notConnectedMeansNoNode() {
        assertFalse(BridgeNodeSource.isConnected())
        assertNull(BridgeNodeSource.focusedInput())
    }

    @Test
    fun connectedWithoutAnActiveWindowRootMeansNoNode() {
        val service = Robolectric.buildService(OpenTalkAccessibilityService::class.java).create().get()
        service.onServiceConnected()
        shadowOf(service).setRootInActiveWindow(null)
        assertTrue(BridgeNodeSource.isConnected())
        assertNull(BridgeNodeSource.focusedInput())
    }

    @Test
    fun theFallbackWindowWithoutAFocusedInputGivesNoNode() {
        val service = Robolectric.buildService(OpenTalkAccessibilityService::class.java).create().get()
        service.onServiceConnected()
        AccessibilityBridge.onInputFocus("com.chat", null, 12, editable = true, sensitive = false)
        shadowOf(service).setRootInActiveWindow(AccessibilityNodeInfo.obtain())
        assertEquals(12, AccessibilityBridge.lastEditableWindowId())
        assertNull(BridgeNodeSource.focusedInput())
    }

    @Test
    fun theDefaultInserterReportsServiceDisabledWhileNotConnected() = runTest {
        val clipboard = FakeClipboardWriter()
        val inserter = AccessibilityTextInserter(clipboard)
        assertEquals(InsertResult.CopiedOnly(CopyReason.SERVICE_DISABLED), inserter.insert("hello", opts))
        assertEquals(listOf("hello" to true), clipboard.writes)
    }

    @Test
    fun theDefaultInserterReportsNoTextFieldWhenConnectedWithoutFocus() = runTest {
        val service = Robolectric.buildService(OpenTalkAccessibilityService::class.java).create().get()
        service.onServiceConnected()
        shadowOf(service).setRootInActiveWindow(null)
        val clipboard = FakeClipboardWriter()
        assertEquals(InsertResult.CopiedOnly(CopyReason.NO_TEXT_FIELD), AccessibilityTextInserter(clipboard).insert("hello", opts))
    }
}
