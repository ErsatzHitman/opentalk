package com.opentalk.android.bubble

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.opentalk.android.model.Toast
import com.opentalk.android.model.ToastAction
import com.opentalk.android.model.ToastKind
import com.opentalk.android.testing.FakeDictationController
import com.opentalk.android.testing.FakeLog
import com.opentalk.android.util.Routes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ToastActionsTest {
    private val controller = FakeDictationController()
    private val log = FakeLog()
    private val opened = mutableListOf<String>()
    private val fallbacks = mutableListOf<Pair<String, String>>()
    private var allowed = true
    private var failing: RuntimeException? = null
    private lateinit var app: Context

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        log.install()
    }

    @After
    fun tearDown() {
        log.uninstall()
    }

    private fun actions() = ToastActions(
        app, controller, { allowed }, { title, route -> fallbacks += title to route },
        open = { _, route ->
            failing?.let { throw it }
            opened += route
        },
    )

    private fun toast(kind: ToastKind = ToastKind.Error(canRetry = false), action: ToastAction? = null) =
        Toast(id = 5, kind = kind, title = "Missing key", detail = null, holdMs = 4000, action = action)

    @Test
    fun anOpenRouteToastOpensTheScreenAndIsDismissed() {
        actions().perform(toast(action = ToastAction.OpenRoute(Routes.STT)))
        assertEquals(listOf(Routes.STT), opened)
        assertEquals(emptyList<Pair<String, String>>(), fallbacks)
        assertEquals(listOf(5L), controller.dismissed)
    }

    @Test
    fun withoutAnOverlayWindowTheRouteBecomesANotification() {
        allowed = false
        actions().perform(toast(action = ToastAction.OpenRoute(Routes.STT)))
        assertEquals(emptyList<String>(), opened)
        assertEquals(listOf("Missing key" to Routes.STT), fallbacks)
        assertEquals(listOf(5L), controller.dismissed)
    }

    @Test
    fun aRefusedBackgroundStartFallsBackToTheNotification() {
        failing = SecurityException("background activity start")
        actions().perform(toast(action = ToastAction.OpenRoute(Routes.PREFS)))
        assertEquals(listOf("Missing key" to Routes.PREFS), fallbacks)
        assertEquals(listOf(5L), controller.dismissed)
    }

    @Test
    fun aRetryToastRetriesTheLastDictation() {
        actions().perform(toast(action = ToastAction.Retry))
        assertEquals(1, controller.retried)
        assertEquals(listOf(5L), controller.dismissed)
    }

    @Test
    fun anErrorToastThatOffersRetryRetriesWithoutAnExplicitAction() {
        actions().perform(toast(kind = ToastKind.Error(canRetry = true)))
        assertEquals(1, controller.retried)
    }

    @Test
    fun aPlainToastIsOnlyDismissed() {
        actions().perform(toast(kind = ToastKind.Copied))
        assertEquals(0, controller.retried)
        assertEquals(emptyList<String>(), opened)
        assertEquals(listOf(5L), controller.dismissed)
    }
}
