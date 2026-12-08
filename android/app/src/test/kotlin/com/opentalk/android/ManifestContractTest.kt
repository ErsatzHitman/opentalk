package com.opentalk.android

import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import com.opentalk.android.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * PLAN 12.1: every component, exported flag, FGS type, tile meta-data and permission is asserted so Packages 6 and 7
 * cannot silently drift. Components and flags come from the real merged manifest through Robolectric's PackageManager;
 * `<queries>`, `<property>` and the attributes the package manager does not expose are read from the source manifest.
 */
@RunWith(RobolectricTestRunner::class)
class ManifestContractTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val pm: PackageManager = context.packageManager
    private fun cn(cls: String) = ComponentName(context.packageName, "com.opentalk.android.$cls")

    private val sourceManifest: Element by lazy {
        val file = File(Fixtures.testdataDir().parentFile, "app/src/main/AndroidManifest.xml")
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file).documentElement
    }

    private fun elements(parent: Element, tag: String): List<Element> =
        (0 until parent.childNodes.length).map { parent.childNodes.item(it) }.filterIsInstance<Element>().filter { it.tagName == tag }

    private fun androidAttr(e: Element, name: String): String = e.getAttributeNS("http://schemas.android.com/apk/res/android", name)

    private fun sourceComponent(tag: String, name: String): Element {
        val app = elements(sourceManifest, "application").single()
        return elements(app, tag).single { androidAttr(it, "name") == name }
    }

    @Test
    fun permissionsAreExactlyThoseOfPlan121() {
        val declared = elements(sourceManifest, "uses-permission").map { androidAttr(it, "name") }.toSet()
        assertEquals(
            setOf(
                "android.permission.INTERNET", "android.permission.RECORD_AUDIO", "android.permission.SYSTEM_ALERT_WINDOW",
                "android.permission.FOREGROUND_SERVICE", "android.permission.FOREGROUND_SERVICE_MICROPHONE",
                "android.permission.FOREGROUND_SERVICE_SPECIAL_USE", "android.permission.POST_NOTIFICATIONS",
                "android.permission.RECEIVE_BOOT_COMPLETED", "android.permission.VIBRATE",
            ),
            declared,
        )
        // The merged manifest must not add the permissions we deliberately do not request.
        val merged = pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().toSet()
        assertTrue(merged.containsAll(declared))
        for (forbidden in listOf("QUERY_ALL_PACKAGES", "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS", "READ_CLIPBOARD")) {
            assertFalse(forbidden, merged.any { it.endsWith(forbidden) })
        }
    }

    @Test
    fun queriesDeclareTheLauncherAndRecognitionIntents() {
        val queries = elements(sourceManifest, "queries").single()
        val intents = elements(queries, "intent").map { i ->
            elements(i, "action").map { androidAttr(it, "name") } to elements(i, "category").map { androidAttr(it, "name") }
        }
        assertTrue(intents.contains(listOf("android.intent.action.MAIN") to listOf("android.intent.category.LAUNCHER")))
        assertTrue(intents.contains(listOf("android.speech.RecognitionService") to emptyList<String>()))
    }

    @Test
    fun applicationFlags() {
        val app = elements(sourceManifest, "application").single()
        assertEquals("false", androidAttr(app, "allowBackup"))
        assertEquals("@xml/data_extraction_rules", androidAttr(app, "dataExtractionRules"))
        assertEquals("@xml/network_security_config", androidAttr(app, "networkSecurityConfig"))
        assertEquals(".OpenTalkApp", androidAttr(app, "name"))
    }

    @Test
    fun bubbleServiceIsPrivateAndSpecialUsePlusMicrophone() {
        val info = pm.getServiceInfo(cn("service.BubbleService"), 0)
        assertFalse(info.exported)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, info.foregroundServiceType)
        val property = elements(sourceComponent("service", ".service.BubbleService"), "property").single()
        assertEquals("android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE", androidAttr(property, "name"))
        assertTrue(androidAttr(property, "value").isNotBlank())
    }

    @Test
    fun accessibilityServiceIsExportedBoundAndConfigured() {
        val info = pm.getServiceInfo(cn("access.OpenTalkAccessibilityService"), PackageManager.GET_META_DATA)
        assertTrue(info.exported)
        assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", info.permission)
        assertTrue(info.metaData.getInt("android.accessibilityservice") != 0)
    }

    @Test
    fun voiceKeyboardIsAnExportedBoundInputMethod() {
        val info = pm.getServiceInfo(cn("ime.VoiceKeyboardService"), PackageManager.GET_META_DATA)
        assertTrue(info.exported)
        assertEquals("android.permission.BIND_INPUT_METHOD", info.permission)
        assertTrue(info.metaData.getInt("android.view.im") != 0)
        val filter = elements(sourceComponent("service", ".ime.VoiceKeyboardService"), "intent-filter").single()
        assertEquals("android.view.InputMethod", androidAttr(elements(filter, "action").single(), "name"))
    }

    @Test
    fun speechInputForOtherAppsAnswersRecognizeSpeech() {
        assertTrue(pm.getActivityInfo(cn("ui.RecognizeSpeechActivity"), 0).exported)
        val filter = elements(sourceComponent("activity", ".ui.RecognizeSpeechActivity"), "intent-filter").single()
        assertEquals("android.speech.action.RECOGNIZE_SPEECH", androidAttr(elements(filter, "action").single(), "name"))
        assertEquals("android.intent.category.DEFAULT", androidAttr(elements(filter, "category").single(), "name"))
    }

    @Test
    fun tileServiceIsExportedBoundAndActiveAndToggleable() {
        val info = pm.getServiceInfo(cn("service.DictationTileService"), PackageManager.GET_META_DATA)
        assertTrue(info.exported)
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", info.permission)
        assertTrue(info.metaData.getBoolean("android.service.quicksettings.ACTIVE_TILE"))
        assertTrue(info.metaData.getBoolean("android.service.quicksettings.TOGGLEABLE_TILE"))
        assertTrue(info.icon != 0)
        assertTrue(info.labelRes != 0)
    }

    @Test
    fun receiversHaveTheRightExportedFlags() {
        assertFalse(pm.getReceiverInfo(cn("service.ActionReceiver"), 0).exported)
        assertTrue(pm.getReceiverInfo(cn("service.BootReceiver"), 0).exported)
        val filter = elements(sourceComponent("receiver", ".service.BootReceiver"), "intent-filter").single()
        assertEquals("android.intent.action.BOOT_COMPLETED", androidAttr(elements(filter, "action").single(), "name"))
    }

    @Test
    fun mainActivityIsTheLauncher() {
        val info = pm.getActivityInfo(cn("ui.MainActivity"), 0)
        assertTrue(info.exported)
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TOP, info.launchMode)
        val filter = elements(sourceComponent("activity", ".ui.MainActivity"), "intent-filter").single()
        assertEquals("android.intent.action.MAIN", androidAttr(elements(filter, "action").single(), "name"))
        assertEquals("android.intent.category.LAUNCHER", androidAttr(elements(filter, "category").single(), "name"))
    }

    @Test
    fun micBootstrapActivityIsInvisibleAndPrivate() {
        val info = pm.getActivityInfo(cn("service.MicBootstrapActivity"), 0)
        assertFalse(info.exported)
        assertTrue(info.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0)
        assertTrue(info.flags and ActivityInfo.FLAG_NO_HISTORY != 0)
        val src = sourceComponent("activity", ".service.MicBootstrapActivity")
        assertEquals("", androidAttr(src, "taskAffinity"))
        assertTrue(src.hasAttributeNS("http://schemas.android.com/apk/res/android", "taskAffinity"))
        assertEquals("false", androidAttr(src, "showWhenLocked"))
        assertEquals("@style/Theme.OpenTalk.Bootstrap", androidAttr(src, "theme"))
    }

    @Test
    fun theApplicationClassIsOpenTalkApp() {
        val appInfo = pm.getApplicationInfo(context.packageName, 0)
        assertNotNull(appInfo)
        assertEquals("com.opentalk.android.OpenTalkApp", appInfo.className)
        assertTrue(context.applicationContext is OpenTalkApp)
    }
}
