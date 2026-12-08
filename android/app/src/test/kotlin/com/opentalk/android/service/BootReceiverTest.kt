package com.opentalk.android.service

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.opentalk.android.access.OpenTalkAccessibilityService
import com.opentalk.android.model.BubblePrefs
import com.opentalk.android.model.OtConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
class BootReceiverTest {
    private lateinit var app: Application
    private val originalFactory = BubbleServiceDeps.factory

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        BubbleServiceDeps.factory = originalFactory
        ShadowSettings.setCanDrawOverlays(false)
    }

    private fun prefs(p: BubblePrefs) {
        TestBubbleDeps(app, OtConfig(bubble = p)).install()
    }

    private fun boot(action: String = Intent.ACTION_BOOT_COMPLETED) = BootReceiver().onReceive(app, Intent(action))

    @Test
    fun startsTheServiceWhenEnabledStartOnBootAndTheOverlayIsAllowed() {
        prefs(BubblePrefs(enabled = true, startOnBoot = true))
        ShadowSettings.setCanDrawOverlays(true)
        boot()
        val started = shadowOf(app).nextStartedService
        assertEquals(ComponentName(app, BubbleService::class.java), started.component)
        assertNull("specialUse only: no promote action at boot", started.action)
    }

    @Test
    fun anEnabledAccessibilityServiceAlsoCounts() {
        prefs(BubblePrefs(enabled = true, startOnBoot = true))
        ShadowSettings.setCanDrawOverlays(false)
        val ours = ComponentName(app, OpenTalkAccessibilityService::class.java).flattenToString()
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "com.other/.Svc:$ours")
        boot()
        assertEquals(ComponentName(app, BubbleService::class.java), shadowOf(app).nextStartedService.component)
    }

    @Test
    fun doesNothingWithoutAnyHost() {
        prefs(BubblePrefs(enabled = true, startOnBoot = true))
        ShadowSettings.setCanDrawOverlays(false)
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "com.other/.Svc")
        boot()
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun doesNothingWhenTheUserDidNotAskForIt() {
        ShadowSettings.setCanDrawOverlays(true)
        prefs(BubblePrefs(enabled = true, startOnBoot = false))
        boot()
        prefs(BubblePrefs(enabled = false, startOnBoot = true))
        boot()
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun ignoresEveryOtherBroadcast() {
        prefs(BubblePrefs(enabled = true, startOnBoot = true))
        ShadowSettings.setCanDrawOverlays(true)
        boot(Intent.ACTION_MY_PACKAGE_REPLACED)
        boot("com.example.FAKE_BOOT")
        assertNull(shadowOf(app).nextStartedService)
    }
}
