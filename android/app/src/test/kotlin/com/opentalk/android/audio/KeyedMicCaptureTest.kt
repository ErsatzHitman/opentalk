package com.opentalk.android.audio

import com.opentalk.android.api.MicDevice
import com.opentalk.android.model.OtConfig
import com.opentalk.android.testing.FakeAudioCapture
import com.opentalk.android.testing.FakeConfigRepository
import com.opentalk.android.testing.FakeMicDeviceLister
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class KeyedMicCaptureTest {
    private val fake = FakeAudioCapture()
    private val mic = FakeMicDeviceLister()

    private fun capture(cfg: OtConfig) = KeyedMicCapture(fake, FakeConfigRepository(cfg), mic)
    private fun started() = fake.events.single { it.startsWith("start(") }

    @Test
    fun theSavedKeyIsResolvedToTheCurrentId() = runBlocking {
        mic.devices = listOf(MicDevice(9, "Blue Yeti", 3, "3|Blue Yeti|usb-1"))
        capture(OtConfig(micDeviceAndroid = 7, micDeviceKey = "3|Blue Yeti|usb-1")).start(7, 0, com.opentalk.android.testing.RecordingCaptureSink(), 1000)
        assertEquals(true, started().startsWith("start(device=9,"))
    }

    @Test
    fun aMissingDeviceMeansTheDefaultNotTheStaleId() = runBlocking {
        mic.devices = listOf(MicDevice(7, "Pixel", 15, "15|Pixel|"))
        capture(OtConfig(micDeviceAndroid = 7, micDeviceKey = "3|Blue Yeti|usb-1")).start(7, 0, com.opentalk.android.testing.RecordingCaptureSink(), 1000)
        assertEquals(true, started().startsWith("start(device=null,"))
    }

    @Test
    fun aConfigWithoutAKeyKeepsItsId() = runBlocking {
        capture(OtConfig(micDeviceAndroid = 7)).start(7, 0, com.opentalk.android.testing.RecordingCaptureSink(), 1000)
        assertEquals(true, started().startsWith("start(device=7,"))
    }
}
