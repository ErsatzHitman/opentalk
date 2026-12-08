package com.opentalk.android.ui

import com.opentalk.android.ui.onboarding.PermissionState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiMiscTest {
    @Test
    fun mainActivityPromotesTheMicTypeOnlyWhenTheBubbleIsOnAndTheMicIsGranted() {
        assertTrue(MainActivity.shouldPromoteMic(bubbleEnabled = true, micGranted = true))
        assertFalse(MainActivity.shouldPromoteMic(bubbleEnabled = true, micGranted = false))
        assertFalse(MainActivity.shouldPromoteMic(bubbleEnabled = false, micGranted = true))
        assertFalse(MainActivity.shouldPromoteMic(bubbleEnabled = false, micGranted = false))
    }

    @Test
    fun theDarkThemeFollowsTheSetting() {
        assertTrue(isDarkTheme("dark", systemDark = false))
        assertFalse(isDarkTheme("light", systemDark = true))
        assertTrue(isDarkTheme("auto", systemDark = true))
        assertFalse(isDarkTheme("auto", systemDark = false))
        assertFalse(isDarkTheme("garbage", systemDark = false))
    }

    @Test
    fun noPermissionsMeansNoBubble() {
        assertFalse(PermissionState().canEnableBubble)
    }
}
