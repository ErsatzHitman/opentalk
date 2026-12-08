package com.opentalk.android.service

import com.opentalk.android.model.BubblePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BootGateTest {
    private val on = BubblePrefs(enabled = true, startOnBoot = true)

    @Test
    fun startsWhenEnabledStartOnBootAndOneHostIsAvailable() {
        assertTrue(BootReceiver.shouldStart(on, canDrawOverlays = true, accessibilityEnabled = false))
        assertTrue(BootReceiver.shouldStart(on, canDrawOverlays = false, accessibilityEnabled = true))
        assertTrue(BootReceiver.shouldStart(on, canDrawOverlays = true, accessibilityEnabled = true))
    }

    @Test
    fun staysOffWithoutAnyHost() {
        assertFalse(BootReceiver.shouldStart(on, canDrawOverlays = false, accessibilityEnabled = false))
    }

    @Test
    fun staysOffWhenTheUserDidNotAskForIt() {
        assertFalse(BootReceiver.shouldStart(on.copy(enabled = false), true, true))
        assertFalse(BootReceiver.shouldStart(on.copy(startOnBoot = false), true, true))
        assertFalse(BootReceiver.shouldStart(BubblePrefs(), true, true))
    }

    @Test
    fun theDefaultsDoNotStartAnything() {
        assertEquals(false, BubblePrefs().enabled)
        assertEquals(false, BubblePrefs().startOnBoot)
    }
}
