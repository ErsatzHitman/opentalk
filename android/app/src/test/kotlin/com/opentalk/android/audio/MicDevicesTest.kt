package com.opentalk.android.audio

import android.media.AudioDeviceInfo
import com.opentalk.android.api.MicDevice
import com.opentalk.android.audio.MicDevices.Raw
import org.junit.Assert.assertEquals
import org.junit.Test

class MicDevicesTest {
    private fun raw(id: Int, type: Int, name: String = "", address: String = "") = Raw(id, type, name, address)

    @Test
    fun `the built-in microphone comes first whatever the system order`() {
        val out = MicDevices.build(
            listOf(
                raw(7, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "WH-1000XM4"),
                raw(3, AudioDeviceInfo.TYPE_USB_HEADSET, "Blue Yeti"),
                raw(1, AudioDeviceInfo.TYPE_BUILTIN_MIC, "Pixel 8"),
                raw(5, AudioDeviceInfo.TYPE_WIRED_HEADSET, ""),
            ),
        )
        assertEquals(listOf(1, 5, 3, 7), out.map { it.id })
        assertEquals("Built-in microphone", out[0].label)
        assertEquals("Wired headset", out[1].label)
        assertEquals("Blue Yeti (USB headset)", out[2].label)
        assertEquals("WH-1000XM4 (Bluetooth)", out[3].label)
        assertEquals(MicDevice(1, "Built-in microphone", AudioDeviceInfo.TYPE_BUILTIN_MIC, "${AudioDeviceInfo.TYPE_BUILTIN_MIC}|Pixel 8|"), out[0])
    }

    @Test
    fun `a name that already says what it is is not repeated`() {
        assertEquals("USB Audio Device", MicDevices.label(raw(1, AudioDeviceInfo.TYPE_USB_DEVICE, "USB Audio Device")))
    }

    @Test
    fun `duplicate ids collapse and duplicate labels are told apart`() {
        val out = MicDevices.build(
            listOf(
                raw(1, AudioDeviceInfo.TYPE_BUILTIN_MIC, "Pixel", "bottom"),
                raw(2, AudioDeviceInfo.TYPE_BUILTIN_MIC, "Pixel", "back"),
                raw(2, AudioDeviceInfo.TYPE_BUILTIN_MIC, "Pixel", "back"),
                raw(3, AudioDeviceInfo.TYPE_USB_DEVICE, "", ""),
                raw(4, AudioDeviceInfo.TYPE_USB_DEVICE, "", ""),
            ),
        )
        assertEquals(listOf(1, 2, 3, 4), out.map { it.id })
        assertEquals(listOf("Built-in microphone (bottom)", "Built-in microphone (back)", "USB 1", "USB 2"), out.map { it.label })
    }

    @Test
    fun `an empty system list gives an empty list`() {
        assertEquals(emptyList<MicDevice>(), MicDevices.build(emptyList()))
    }

    @Test
    fun `unknown types still get a label`() {
        assertEquals("Audio input", MicDevices.typeLabel(9999))
        assertEquals("Bluetooth", MicDevices.typeLabel(26)) // BLE headset
    }

    @Test
    fun `a saved choice follows the device across a changed id and never falls back to a stale one`() {
        val before = MicDevices.build(listOf(raw(1, AudioDeviceInfo.TYPE_BUILTIN_MIC, "Pixel"), raw(7, AudioDeviceInfo.TYPE_USB_HEADSET, "Blue Yeti", "usb-1")))
        val key = before.single { it.id == 7 }.key
        // after a reconnect / reboot the framework hands out other ids
        val after = MicDevices.build(listOf(raw(2, AudioDeviceInfo.TYPE_BUILTIN_MIC, "Pixel"), raw(9, AudioDeviceInfo.TYPE_USB_HEADSET, "Blue Yeti", "usb-1")))
        assertEquals(9, MicDevices.resolveId(key, 7, after))
        // unplugged, and its old id now belongs to the built-in microphone: the default, not that one
        val unplugged = MicDevices.build(listOf(raw(7, AudioDeviceInfo.TYPE_BUILTIN_MIC, "Pixel")))
        assertEquals(null, MicDevices.resolveId(key, 7, unplugged))
        // a config without a key (older build) keeps its id; no choice at all is the default
        assertEquals(7, MicDevices.resolveId(null, 7, unplugged))
        assertEquals(null, MicDevices.resolveId(null, null, unplugged))
    }

    @Test
    fun `two devices of one type and name are told apart by their address`() {
        val out = MicDevices.build(listOf(raw(3, AudioDeviceInfo.TYPE_USB_DEVICE, "Mic", "a"), raw(4, AudioDeviceInfo.TYPE_USB_DEVICE, "Mic", "b")))
        assertEquals(2, out.map { it.key }.toSet().size)
    }
}
