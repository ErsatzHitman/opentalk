package com.opentalk.android.access

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.view.accessibility.AccessibilityEvent
import androidx.test.core.app.ApplicationProvider
import com.opentalk.android.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** PLAN 8.1: the config XML matches the spec exactly, read back through the framework's own parser. */
@RunWith(RobolectricTestRunner::class)
class AccessibilityServiceConfigTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private val info: AccessibilityServiceInfo by lazy {
        val intent = Intent(AccessibilityService.SERVICE_INTERFACE).setPackage(context.packageName)
        val resolved: ResolveInfo = context.packageManager
            .queryIntentServices(intent, PackageManager.GET_META_DATA)
            .single { it.serviceInfo.name == "com.opentalk.android.access.OpenTalkAccessibilityService" }
        // The (ResolveInfo, Context) constructor is the framework's parser for the meta-data XML; it is @hide in the SDK stubs.
        AccessibilityServiceInfo::class.java
            .getConstructor(ResolveInfo::class.java, Context::class.java)
            .newInstance(resolved, context)
    }

    private val sourceXml: String by lazy {
        File(Fixtures.testdataDir().parentFile, "app/src/main/res/xml/accessibility_service_config.xml").readText()
    }

    @Test
    fun eventTypesAreExactlyWindowStateViewFocusedAndWindowsChanged() {
        val expected = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_VIEW_FOCUSED or
            AccessibilityEvent.TYPE_WINDOWS_CHANGED
        assertEquals(expected, info.eventTypes)
        assertEquals(0, info.eventTypes and AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED)
    }

    @Test
    fun onlyFlagRetrieveInteractiveWindows() {
        assertEquals(AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS, info.flags)
        assertEquals(0, info.flags and AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS)
        assertEquals(0, info.flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS)
        assertEquals(0, info.flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE)
        assertEquals(0, info.flags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS)
        assertEquals(0, info.flags and AccessibilityServiceInfo.FLAG_REQUEST_ACCESSIBILITY_BUTTON)
    }

    @Test
    fun feedbackIsGenericOnly() {
        assertEquals(AccessibilityServiceInfo.FEEDBACK_GENERIC, info.feedbackType)
    }

    @Test
    fun canRetrieveWindowContentWithAHundredMillisTimeoutAndNoPackageFilter() {
        assertTrue(info.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT != 0)
        assertEquals(100L, info.notificationTimeout)
        assertNull(info.packageNames)
    }

    @Test
    fun noGesturesNoTouchExplorationNoKeyEvents() {
        val c = info.capabilities
        assertEquals(0, c and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES)
        assertEquals(0, c and AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_TOUCH_EXPLORATION)
        assertEquals(0, c and AccessibilityServiceInfo.CAPABILITY_CAN_REQUEST_FILTER_KEY_EVENTS)
    }

    @Test
    fun notDeclaredAsAnAccessibilityTool() {
        assertFalse(info.isAccessibilityTool)
        assertFalse(sourceXml.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "").contains("isAccessibilityTool"))
    }

    @Test
    fun descriptionAndSettingsActivityAreWired() {
        assertEquals(context.getString(com.opentalk.android.R.string.a11y_service_description), info.loadDescription(context.packageManager))
        assertNotNull(info.settingsActivityName)
        assertEquals("com.opentalk.android.ui.MainActivity", ComponentName.unflattenFromString("${context.packageName}/${info.settingsActivityName}")?.className ?: info.settingsActivityName)
    }

    @Test
    fun sourceXmlNamesNoForbiddenFlagsOrEvents() {
        for (forbidden in listOf("typeViewTextSelectionChanged", "flagIncludeNotImportantViews", "flagReportViewIds", "flagRequestTouchExplorationMode",
            "flagRequestFilterKeyEvents", "canPerformGestures", "canRequestTouchExplorationMode", "canRequestFilterKeyEvents", "packageNames")) {
            assertFalse(forbidden, sourceXml.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "").contains(forbidden))
        }
    }
}
