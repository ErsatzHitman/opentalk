package com.opentalk.android.service

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.opentalk.android.engine.MicForegroundHolder
import com.opentalk.android.model.BubblePrefs
import com.opentalk.android.model.DictationUiState
import com.opentalk.android.model.Input
import com.opentalk.android.util.Routes
import com.opentalk.android.model.ToastKind
import com.opentalk.android.model.ToastAction
import com.opentalk.android.model.Toast
import com.opentalk.android.model.MicEnsureResult
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.UiPhase
import com.opentalk.android.util.Intents
import kotlinx.coroutines.runBlocking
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

@RunWith(RobolectricTestRunner::class)
class BubbleServiceTest {
    private lateinit var app: Application
    private lateinit var deps: TestBubbleDeps
    private val originalFactory = BubbleServiceDeps.factory
    private val enabled = OtConfig(bubble = BubblePrefs(enabled = true, visible = true))

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        deps = TestBubbleDeps(app, enabled).also { it.install() }
    }

    @After
    fun tearDown() {
        MicForegroundHolder.impl = null
        BubbleServiceDeps.factory = originalFactory
    }

    private fun start(action: String? = null, grantMic: Boolean = false): ServiceController<BubbleService> {
        if (grantMic) shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val intent = Intent(app, BubbleService::class.java).also { if (action != null) it.action = action }
        val c = Robolectric.buildService(BubbleService::class.java, intent).create().startCommand(0, 1)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        return c
    }

    /** The ongoing notification as the system shows it (startForeground and later notify() share its id). */
    private fun posted(): android.app.Notification? =
        shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(Notifications.ID_FOREGROUND)

    private fun idle() = shadowOf(android.os.Looper.getMainLooper()).idle()

    private val micType = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE

    // --- channels and foreground ---------------------------------------------------------------------

    @Test
    fun createsBothNotificationChannels() {
        start()
        val nm = app.getSystemService(NotificationManager::class.java)
        assertEquals(NotificationManager.IMPORTANCE_LOW, nm.getNotificationChannel(Notifications.CHANNEL_BUBBLE).importance)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, nm.getNotificationChannel(Notifications.CHANNEL_ALERT).importance)
    }

    @Test
    fun aPlainStartPromotesSpecialUseOnly() {
        val c = start()
        val shadow = shadowOf(c.get())
        assertEquals(Notifications.ID_FOREGROUND, shadow.lastForegroundNotificationId)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, c.get().foregroundServiceType)
        assertFalse(c.get().promotedNow)
    }

    @Test
    fun theNotificationActionPromotesTheMicrophoneWhenTheUserGrantedIt() {
        val c = start(Intents.ACTION_PROMOTE_MIC, grantMic = true)
        assertEquals(micType, c.get().foregroundServiceType)
        assertTrue(c.get().promotedNow)
    }

    @Test
    fun withoutRecordAudioTheMicrophoneTypeIsNeverRequested() {
        val c = start(Intents.ACTION_PROMOTE_MIC, grantMic = false)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, c.get().foregroundServiceType)
        assertFalse(c.get().promotedNow)
        assertFalse(c.get().promoteMic())
    }

    @Test
    fun aTogglePromotesThenDispatches() {
        val c = start(Intents.ACTION_TOGGLE, grantMic = true)
        assertEquals(micType, c.get().foregroundServiceType)
        assertEquals(listOf<Input>(Input.Toggle), deps.fakeController.inputs)
    }

    @Test
    fun promoteMicIsCallableFromAnActivityAndIsIdempotent() {
        val c = start(grantMic = true)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, c.get().foregroundServiceType)
        assertTrue(c.get().promoteMic())
        assertEquals(micType, c.get().foregroundServiceType)
        assertTrue(c.get().promoteMic())
        assertTrue(c.get().promotedNow)
    }

    @Test
    fun invalidateDemotesToSpecialUseAndAnEligibleContextPromotesAgain() {
        deps.canDraw = false // no bootstrap activity either: the ladder ends at the hint
        BubbleService.resetHintForTests()
        val c = start(Intents.ACTION_PROMOTE_MIC, grantMic = true)
        assertTrue(c.get().promotedNow)
        MicForegroundHolder.invalidate() // the recording was silenced although startForeground did not throw
        idle()
        assertFalse(c.get().promotedNow)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, c.get().foregroundServiceType)
        // R1 is not trusted again after a silenced promotion: the tap alone no longer "succeeds"
        assertEquals(MicEnsureResult.NEEDS_APP_OPEN, runBlocking { MicForegroundHolder.ensure() })
        assertFalse(c.get().promotedNow)
        // the app became visible (an eligible context) and promoted the service: ready again
        assertTrue(c.get().promoteMic())
        assertEquals(MicEnsureResult.READY, runBlocking { MicForegroundHolder.ensure() })
        assertEquals(micType, c.get().foregroundServiceType)
        BubbleService.resetHintForTests()
    }

    @Test
    fun aRefusedMicrophonePromotionKeepsSpecialUseAndReportsFailure() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val c = start()
        val refuse = IllegalStateException("ForegroundServiceStartNotAllowedException stand-in")
        shadowOf(c.get()).setThrowInStartForeground(refuse)
        assertFalse(c.get().promoteMic())
        assertFalse(c.get().promotedNow)
        shadowOf(c.get()).setThrowInStartForeground(null)
        assertTrue(c.get().promoteMic())
    }

    @Test
    fun aSecurityRefusalIsSurvivedToo() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val c = start()
        shadowOf(c.get()).setThrowInStartForeground(SecurityException("not allowed"))
        assertFalse(c.get().promoteMic())
        assertFalse(c.get().promotedNow)
    }

    @Test
    fun aRefusedForegroundStartStopsTheService() {
        val c = Robolectric.buildService(BubbleService::class.java, Intent(app, BubbleService::class.java)).create()
        shadowOf(c.get()).setThrowInStartForeground(IllegalStateException("refused"))
        c.startCommand(0, 1)
        assertTrue(shadowOf(c.get()).isStoppedBySelf)
    }

    // --- registration and teardown -------------------------------------------------------------------

    @Test
    fun registersTheMicForegroundHolderAndClearsItOnDestroy() {
        assertNull(MicForegroundHolder.impl)
        val c = start()
        assertNotNull(MicForegroundHolder.impl)
        assertSame(BubbleService.current, c.get())
        c.destroy()
        assertNull(MicForegroundHolder.impl)
        assertNull(BubbleService.current)
    }

    @Test
    fun ensureThroughTheHolderPromotesTheRunningService() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val c = start()
        assertFalse(c.get().promotedNow)
        assertEquals(MicEnsureResult.READY, runBlocking { MicForegroundHolder.ensure() })
        assertTrue(c.get().promotedNow)
    }

    @Test
    fun ensureWithoutThePermissionReportsIt() {
        start()
        assertEquals(MicEnsureResult.NO_PERMISSION, runBlocking { MicForegroundHolder.ensure() })
    }

    @Test
    fun destroyCancelsTheDictationButNeverShutsTheAppScopedControllerDown() {
        val c = start()
        c.destroy()
        assertFalse(deps.fakeController.shutdownCalled)
        assertEquals(Input.Cancel, deps.fakeController.inputs.last())
        assertTrue(shadowOf(c.get()).isForegroundStopped)
    }

    // --- the window ----------------------------------------------------------------------------------

    @Test
    fun theWindowIsAddedOnceAndRemovedInOnDestroy() {
        val c = start()
        assertEquals(1, deps.wm.entries.size)
        assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, deps.wm.types.single())
        // state changes and config echoes never add a second one
        deps.fakeController.uiState.value = DictationUiState(phase = UiPhase.RECORDING)
        idle()
        runBlocking { deps.fakeConfig.update { it.copy(theme = "light") } }
        idle()
        assertEquals(1, deps.wm.log.count { it.startsWith("add") })
        c.destroy()
        assertEquals(0, deps.wm.entries.size)
    }

    @Test
    fun noWindowWhileTheBubbleIsDisabled() {
        deps.fakeConfig.also { runBlocking { it.update { c -> c.copy(bubble = c.bubble.copy(enabled = false)) } } }
        start()
        assertEquals(0, deps.wm.entries.size)
    }

    @Test
    fun noWindowWithoutAnyHost() {
        deps.canDraw = false
        start()
        assertEquals(0, deps.wm.entries.size)
    }

    @Test
    fun aHostSwitchReAddsTheWindowWithTheNewType() {
        val c = start()
        assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, deps.wm.types.single())
        deps.fakeHost.setConnected(true)
        idle()
        assertEquals(1, deps.wm.entries.size)
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, deps.wm.types.single())
        assertEquals(2, deps.wm.log.count { it.startsWith("add") })
        deps.fakeHost.setConnected(false)
        idle()
        assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, deps.wm.types.single())
        c.destroy()
        assertEquals(0, deps.wm.entries.size)
    }

    @Test
    fun aConnectedAccessibilityServiceMayStartTheBootstrapActivityAndRoutesFromTheBackground() {
        deps.canDraw = false
        deps.fakeHost.setConnected(true) // the system binds the accessibility service: a background-start exemption
        val c = start()
        assertTrue(c.get().startBootstrap())
        assertNotNull(shadowOf(app).nextStartedActivity)
        c.get().onToast(
            Toast(5L, ToastKind.Error(false), "Add your Groq key", null, 4000L, ToastAction.OpenRoute(Routes.STT)),
        )
        assertNotNull("the route starts directly", shadowOf(app).nextStartedActivity)
        assertEquals(listOf(5L), deps.fakeController.dismissed)
    }

    @Test
    fun withNeitherExemptionNothingStartsFromTheBackgroundAndRoutesUseTheNotification() {
        deps.canDraw = false
        val c = start()
        assertFalse("the bootstrap activity would be dropped silently, so it is unavailable", c.get().startBootstrap())
        assertNull(shadowOf(app).nextStartedActivity)
        c.get().onToast(
            Toast(5L, ToastKind.Error(false), "Add your Groq key", null, 4000L, ToastAction.OpenRoute(Routes.STT)),
        )
        assertNull("the route goes through the notification fallback instead", shadowOf(app).nextStartedActivity)
        assertEquals(listOf(5L), deps.fakeController.dismissed)
    }

    @Test
    fun theMicHintIsPostedOncePerProcessEvenAcrossServiceInstances() {
        BubbleService.resetHintForTests()
        val nm = org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
        val before = nm.allNotifications.size
        start().get().notifyNeedsApp()
        val afterFirst = nm.allNotifications.size
        assertTrue("the hint was posted", afterFirst > before)
        start().get().notifyNeedsApp() // a recreated service instance
        assertEquals("not posted again", afterFirst, nm.allNotifications.size)
        BubbleService.resetHintForTests()
    }

    @Test
    fun withTheOverlayPermissionTheBootstrapActivityAndRoutesStartDirectly() {
        deps.canDraw = true
        val c = start()
        assertTrue(c.get().startBootstrap())
        assertNotNull(shadowOf(app).nextStartedActivity)
    }

    // --- notification actions ------------------------------------------------------------------------

    @Test
    fun cancelAndRetryReachTheController() {
        val c = start(Intents.ACTION_CANCEL)
        assertEquals(listOf<Input>(Input.Cancel), deps.fakeController.inputs)
        c.get().onStartCommand(Intent(app, BubbleService::class.java).setAction(Intents.ACTION_RETRY), 0, 2)
        assertEquals(1, deps.fakeController.retried)
    }

    @Test
    fun hideAndShowTogglePersistedVisibilityAndTheWindow() {
        val c = start()
        assertEquals(1, deps.wm.entries.size)
        c.get().onStartCommand(Intent(app, BubbleService::class.java).setAction(Intents.ACTION_HIDE), 0, 2)
        idle()
        assertFalse(deps.fakeConfig.snapshot().bubble.visible)
        assertEquals(0, deps.wm.entries.size)
        c.get().onStartCommand(Intent(app, BubbleService::class.java).setAction(Intents.ACTION_SHOW), 0, 3)
        idle()
        assertTrue(deps.fakeConfig.snapshot().bubble.visible)
        assertEquals(1, deps.wm.entries.size)
    }

    @Test
    fun quitStopsTheService() {
        val c = start()
        c.get().onStartCommand(Intent(app, BubbleService::class.java).setAction(Intents.ACTION_QUIT), 0, 2)
        assertTrue(shadowOf(c.get()).isStoppedBySelf)
    }

    @Test
    fun theOngoingNotificationOffersEnableMicrophoneUntilPromoted() {
        val c = start(grantMic = true)
        fun labels(): List<String> = posted()?.actions.orEmpty().map { it.title.toString() }
        assertEquals(app.getString(com.opentalk.android.R.string.notif_action_enable_mic), labels().first())
        c.get().promoteMic()
        assertFalse(app.getString(com.opentalk.android.R.string.notif_action_enable_mic) in labels())
    }

    @Test
    fun theNotificationFollowsTheDictationPhase() {
        val c = start(grantMic = true)
        deps.fakeController.uiState.value = DictationUiState(phase = UiPhase.RECORDING)
        idle()
        val labels = posted()?.actions.orEmpty().map { it.title.toString() }
        assertTrue(app.getString(com.opentalk.android.R.string.notif_action_stop) in labels)
        assertTrue(app.getString(com.opentalk.android.R.string.notif_action_cancel) in labels)
        assertFalse(app.getString(com.opentalk.android.R.string.notif_action_start) in labels)
    }

    @Test
    fun theOngoingNotificationUsesTheBubbleChannelAndIsOngoing() {
        val c = start()
        val n = posted()!!
        assertEquals(Notifications.CHANNEL_BUBBLE, n.channelId)
        assertTrue((n.flags and android.app.Notification.FLAG_ONGOING_EVENT) != 0)
        assertTrue("every action is an immutable PendingIntent", n.actions.all { a -> a.actionIntent != null })
    }

    @Test
    fun theServiceStopsItselfOnceIdleWhenTheBubbleIsOff() {
        runBlocking { deps.fakeConfig.update { c -> c.copy(bubble = c.bubble.copy(enabled = false)) } }
        val c = start(Intents.ACTION_TOGGLE)
        deps.fakeController.uiState.value = DictationUiState(phase = UiPhase.IDLE)
        idle()
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(6))
        assertTrue(shadowOf(c.get()).isStoppedBySelf)
    }
}
