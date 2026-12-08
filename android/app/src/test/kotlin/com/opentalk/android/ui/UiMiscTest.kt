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
    fun onlyKnownRoutesCanBeOpenedFromAnIntentExtra() {
        for (r in listOf("home", "onboarding", "stt", "cleanup", "dictionary", "snippets", "history", "prefs", "privacy", "about", "snippet/3", "snippet/-1", "history/1700000000000")) {
            assertTrue(r, com.opentalk.android.util.Routes.isKnown(r))
        }
        for (r in listOf("", " ", "nope", "history/abc", "snippet/", "snippet/{index}", "history/{id}", "home/../prefs", "HOME", "history/1/2")) {
            assertFalse(r, com.opentalk.android.util.Routes.isKnown(r))
        }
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
