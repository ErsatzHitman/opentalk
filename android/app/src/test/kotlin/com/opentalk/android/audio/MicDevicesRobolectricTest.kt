package com.opentalk.android.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.AudioDeviceInfoBuilder

@RunWith(RobolectricTestRunner::class)
class MicDevicesRobolectricTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `no input devices gives an empty list`() {
        shadowOf(ctx.getSystemService(AudioManager::class.java)).setInputDevices(emptyList())
        assertEquals(emptyList<Any>(), MicDevices(ctx).list())
    }

    @Test
    fun `the framework list is read through GET_DEVICES_INPUTS`() {
        val builtin = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_MIC).build()
        shadowOf(ctx.getSystemService(AudioManager::class.java)).setInputDevices(listOf(builtin))
        val list = MicDevices(ctx).list()
        assertEquals(1, list.size)
        // Robolectric's AudioDeviceInfo does not round-trip the type; the labelling rules are in MicDevicesTest.
        assertTrue(list[0].label.isNotBlank())
    }
}
