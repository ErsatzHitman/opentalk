package com.opentalk.android.service

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.opentalk.android.testing.FakeLog
import com.opentalk.android.util.Intents
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class ActionReceiverTest {
    private lateinit var app: Application
    private val log = FakeLog()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        log.install()
    }

    @After
    fun tearDown() {
        log.uninstall()
    }

    private fun fire(action: String?) = ActionReceiver().onReceive(app, Intent(app, ActionReceiver::class.java).also { it.action = action })

    @Test
    fun everyServiceActionIsForwardedToTheBubbleService() {
        for (action in listOf(Intents.ACTION_TOGGLE, Intents.ACTION_CANCEL, Intents.ACTION_RETRY, Intents.ACTION_HIDE, Intents.ACTION_SHOW)) {
            fire(action)
            val started = shadowOf(app).nextStartedService
            assertEquals(action, started.action)
            assertEquals(ComponentName(app, BubbleService::class.java), started.component)
        }
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun enableMicrophoneStartsTheServiceWithThePromoteAction() {
        fire(Intents.ACTION_PROMOTE_MIC)
        val started = shadowOf(app).nextStartedService
        assertEquals(Intents.ACTION_PROMOTE_MIC, started.action)
        assertEquals(ComponentName(app, BubbleService::class.java), started.component)
    }

    @Test
    fun aRefusedForegroundStartIsLoggedNotThrown() {
        val refusing = object : android.content.ContextWrapper(app) {
            override fun startForegroundService(service: Intent?): ComponentName =
                throw IllegalStateException("ForegroundServiceStartNotAllowedException")
        }
        for (action in listOf(Intents.ACTION_TOGGLE, Intents.ACTION_PROMOTE_MIC)) {
            ActionReceiver().onReceive(refusing, Intent(app, ActionReceiver::class.java).also { it.action = action })
        }
        assertEquals(false, Intents.promoteMic(refusing))
        assertTrue(log.messages().isNotEmpty())
    }

    @Test
    fun quitStopsTheService() {
        fire(Intents.ACTION_QUIT)
        val stopped = shadowOf(app).nextStoppedService
        assertEquals(ComponentName(app, BubbleService::class.java), stopped.component)
        assertNull("quit must not start the service just to stop it", shadowOf(app).nextStartedService)
    }

    @Test
    fun unknownAndMissingActionsAreIgnored() {
        fire("com.example.EVIL")
        fire(null)
        assertNull(shadowOf(app).nextStartedService)
        assertNull(shadowOf(app).nextStoppedService)
        assertTrue(log.messages().isNotEmpty())
    }
}
