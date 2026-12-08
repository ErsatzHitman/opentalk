package com.opentalk.android.ui.prefs

import com.opentalk.android.api.MicDevice
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.OtConfig
import com.opentalk.android.testing.Fixtures
import com.opentalk.android.ui.UiHarness
import com.opentalk.android.ui.ViewModelTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrefsViewModelTest : ViewModelTest() {
    @Test
    fun everyPreferenceWritesThroughConfigRepositoryAndSurvivesARestart() {
        val h = UiHarness()
        val vm = PrefsViewModel(h.deps())
        vm.setTheme("dark")
        vm.setAudioCues(false)
        vm.setPauseMedia(false)
        vm.setAutoPaste(false)
        vm.setKeepInClipboard(true)
        vm.setSmartSpacing(false)
        vm.setShowAppBubble(false)
        vm.setLanguage("fr")
        vm.setMicDevice(42)
        vm.setBubbleSize(56)
        vm.setBubbleOpacity(0.7f)
        vm.setHaptics(false)
        vm.setStartOnBoot(true)
        vm.setHistoryEnabled(false)
        vm.setKeepFailedAudio(false)
        vm.setSaveDiscarded(true)
        vm.setRetentionDays(30)
        val c = h.restarted()
        assertEquals("dark", c.theme)
        assertFalse(c.audioCues)
        assertFalse(c.pauseMedia)
        assertFalse(c.autoPaste)
        assertTrue(c.keepInClipboard)
        assertFalse(c.smartSpacing)
        assertFalse(c.showAppBubble)
        assertEquals("fr", c.language)
        assertEquals(42, c.micDeviceAndroid)
        assertEquals(56, c.bubble.sizeDp)
        assertEquals(0.7f, c.bubble.opacity, 0.001f)
        assertFalse(c.bubble.haptics)
        assertTrue(c.bubble.startOnBoot)
        assertFalse(c.historyEnabled)
        assertFalse(c.keepFailedAudio)
        assertTrue(c.saveDiscarded)
        assertEquals(30, c.historyRetentionDays)
        assertEquals(17, h.configRepo.updates)
    }

    @Test
    fun bubbleSizeAndOpacityAreClamped() {
        val h = UiHarness()
        val vm = PrefsViewModel(h.deps())
        vm.setBubbleSize(500)
        vm.setBubbleOpacity(0.1f)
        assertEquals(64, h.configRepo.snapshot().bubble.sizeDp)
        assertEquals(0.4f, h.configRepo.snapshot().bubble.opacity, 0.001f)
        vm.setBubbleSize(3)
        assertEquals(32, h.configRepo.snapshot().bubble.sizeDp)
    }

    @Test
    fun theMicDevicePickerListsTheDevicesAndTheDefaultResetsToNull() {
        val h = UiHarness(OtConfig(micDeviceAndroid = 7))
        h.mic.devices = listOf(MicDevice(7, "Headset", 3), MicDevice(8, "USB", 3))
        val vm = PrefsViewModel(h.deps())
        assertEquals(listOf(7, 8), vm.devices.value.map { it.id })
        vm.setMicDevice(null)
        assertNull(h.restarted().micDeviceAndroid)
        h.mic.devices = emptyList()
        vm.refreshDevices()
        assertTrue(vm.devices.value.isEmpty())
    }

    @Test
    fun retentionDaysAreStoredAndZeroMeansKeepEverything() {
        val h = UiHarness()
        val vm = PrefsViewModel(h.deps())
        vm.setRetentionDays(7)
        assertEquals(7, h.configRepo.snapshot().historyRetentionDays)
        vm.setRetentionDays(0)
        assertEquals(0, h.configRepo.snapshot().historyRetentionDays)
    }

    @Test
    fun retentionIndexRoundsAnUnlistedValueUpToTheNextLongerPeriod() {
        assertEquals(0, SettingsChoices.retentionIndex(0))
        assertEquals(2, SettingsChoices.retentionIndex(30))
        assertEquals(2, SettingsChoices.retentionIndex(20))
        assertEquals(4, SettingsChoices.retentionIndex(200))
        assertEquals(0, SettingsChoices.retentionIndex(9999))
    }

    @Test
    fun clearHistoryEmptiesTheStore() {
        val h = UiHarness(entries = listOf(HistoryEntry(id = 1, text = "x")))
        PrefsViewModel(h.deps()).clearHistory()
        assertTrue(runBlocking { h.history.load(10) }.isEmpty())
    }

    @Test
    fun resetAppDataWipesConfigHistorySecretsAndStopsTheBubble() {
        val h = UiHarness(Fixtures.fullyPopulatedConfig(), entries = listOf(HistoryEntry(id = 1, text = "x")))
        SettingsChoices.allSecretNames.forEach { h.secrets.set(it, "secret-value-1234") }
        PrefsViewModel(h.deps()).resetAppData()
        assertEquals(OtConfig(), h.configRepo.snapshot())
        assertTrue(runBlocking { h.history.load(10) }.isEmpty())
        SettingsChoices.allSecretNames.forEach { assertFalse(it, h.secrets.has(it)) }
        assertEquals(1, h.bubble.stops)
        assertNotEquals(Fixtures.fullyPopulatedConfig(), h.configRepo.snapshot())
    }

    @Test
    fun theChosenMicrophoneIsSavedWithItsStableKeyAndTheDefaultClearsBoth() {
        val h = UiHarness()
        h.mic.devices = listOf(MicDevice(9, "Blue Yeti", 3, "3|Blue Yeti|usb-1"))
        val vm = PrefsViewModel(h.deps())
        vm.setMicDevice(9)
        assertEquals(9, h.configRepo.snapshot().micDeviceAndroid)
        assertEquals("3|Blue Yeti|usb-1", h.configRepo.snapshot().micDeviceKey)
        vm.setMicDevice(null)
        assertNull(h.configRepo.snapshot().micDeviceAndroid)
        assertNull(h.configRepo.snapshot().micDeviceKey)
    }
}
