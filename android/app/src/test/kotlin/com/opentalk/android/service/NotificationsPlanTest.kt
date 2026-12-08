package com.opentalk.android.service

import com.opentalk.android.R
import com.opentalk.android.model.UiPhase
import com.opentalk.android.service.Notifications.Act
import com.opentalk.android.service.Notifications.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationsPlanTest {
    private val promoted = State(micPromoted = true)

    @Test
    fun idleOffersStartThenHideSettingsAndQuit() {
        assertEquals(listOf(Act.START, Act.HIDE, Act.SETTINGS, Act.QUIT), Notifications.actionsFor(promoted))
    }

    @Test
    fun theMicrophoneActionComesFirstWhileNotPromoted() {
        val a = Notifications.actionsFor(State(micPromoted = false))
        assertEquals(Act.ENABLE_MIC, a.first())
        assertFalse(Act.ENABLE_MIC in Notifications.actionsFor(promoted))
    }

    @Test
    fun recordingOffersStopAndCancel() {
        for (p in listOf(UiPhase.PREPARING, UiPhase.RECORDING)) {
            val a = Notifications.actionsFor(promoted.copy(phase = p))
            assertEquals(listOf(Act.STOP, Act.CANCEL), a.take(2))
            assertFalse(Act.START in a)
        }
    }

    @Test
    fun thinkingOffersCancelOnly() {
        val a = Notifications.actionsFor(promoted.copy(phase = UiPhase.THINKING))
        assertEquals(Act.CANCEL, a.first())
        assertFalse(Act.START in a || Act.STOP in a)
    }

    @Test
    fun retryAppearsOnlyWhenOfferedAndIdle() {
        assertTrue(Act.RETRY in Notifications.actionsFor(promoted.copy(canRetry = true)))
        assertFalse(Act.RETRY in Notifications.actionsFor(promoted))
        assertFalse(Act.RETRY in Notifications.actionsFor(promoted.copy(canRetry = true, phase = UiPhase.RECORDING)))
    }

    @Test
    fun hiddenBubbleOffersShowInsteadOfHide() {
        val a = Notifications.actionsFor(promoted.copy(bubbleVisible = false))
        assertTrue(Act.SHOW in a)
        assertFalse(Act.HIDE in a)
    }

    @Test
    fun everyButtonBarSettingsTargetsAnIntentAction() {
        for (act in Act.values()) {
            if (act == Act.SETTINGS) assertEquals(null, act.action) else assertTrue("$act has an action", act.action != null)
        }
        assertEquals(Act.START.action, Act.STOP.action) // one toggle, two labels
    }

    @Test
    fun theTextExplainsWhatIsMissing() {
        assertEquals(R.string.notif_text_recording, Notifications.textFor(promoted.copy(phase = UiPhase.RECORDING)))
        assertEquals(R.string.notif_text_thinking, Notifications.textFor(promoted.copy(phase = UiPhase.THINKING)))
        assertEquals(R.string.notif_text_no_host, Notifications.textFor(promoted.copy(noHost = true)))
        assertEquals(R.string.notif_text_enable_mic, Notifications.textFor(State(micPromoted = false)))
        assertEquals(R.string.notif_text_hidden, Notifications.textFor(promoted.copy(bubbleVisible = false)))
        assertEquals(R.string.notif_text_idle, Notifications.textFor(promoted))
    }
}
