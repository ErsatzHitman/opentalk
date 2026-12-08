package com.opentalk.android.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.opentalk.android.api.MicDevice
import com.opentalk.android.api.MicDeviceLister

/**
 * Lists `AudioManager.getDevices(GET_DEVICES_INPUTS)` as [MicDevice]s, built-in microphone first (PLAN 9). The pure
 * ordering and labelling lives in [build] so it is unit-tested without a device.
 */
class MicDevices(context: Context) : MicDeviceLister {
    private val audioManager: AudioManager? = context.applicationContext.getSystemService(AudioManager::class.java)

    override fun list(): List<MicDevice> {
        val am = audioManager ?: return emptyList()
        val devices = try {
            am.getDevices(AudioManager.GET_DEVICES_INPUTS)
        } catch (_: RuntimeException) {
            return emptyList()
        }
        return build(devices.map { Raw(it.id, it.type, it.productName?.toString().orEmpty(), it.address.orEmpty()) })
    }

    /** What the pure code needs from an `AudioDeviceInfo`. */
    data class Raw(val id: Int, val type: Int, val productName: String, val address: String)

    companion object {
        // AudioDeviceInfo.TYPE_* (API 29 values are compile-time constants; the API 31 ones are written out).
        private const val TYPE_BLE_HEADSET = 26

        /** Built-in microphone first, then wired, USB, Bluetooth and the rest by type; ties keep the system order. */
        fun build(raw: List<Raw>): List<MicDevice> {
            val sorted = raw.distinctBy { it.id }.sortedBy { rank(it.type) }
            val labels = sorted.map { label(it) }
            val dupes = labels.groupingBy { it }.eachCount()
            val seen = HashMap<String, Int>()
            return sorted.mapIndexed { i, d ->
                var l = labels[i]
                if ((dupes[l] ?: 0) > 1) {
                    val n = (seen[l] ?: 0) + 1
                    seen[l] = n
                    l = if (d.address.isNotBlank()) "$l (${d.address})" else "$l $n"
                }
                MicDevice(d.id, l, d.type, keyOf(d))
            }
        }

        /** The identity that survives a reconnect or a reboot (the framework reassigns `AudioDeviceInfo.id`). */
        fun keyOf(d: Raw): String = "${d.type}|${d.productName.trim()}|${d.address.trim()}"

        /**
         * The current id of the saved choice. A saved [key] is matched against the present devices and never falls back to
         * the stored [legacyId] (that id may belong to another device by now): no match means the system default. A config
         * without a key (saved by an older build) keeps using its id.
         */
        fun resolveId(key: String?, legacyId: Int?, devices: List<MicDevice>): Int? = when {
            key != null -> devices.firstOrNull { it.key == key }?.id
            else -> legacyId
        }

        fun label(d: Raw): String {
            val name = d.productName.trim()
            if (d.type == AudioDeviceInfo.TYPE_BUILTIN_MIC) return "Built-in microphone"
            val kind = typeLabel(d.type)
            return when {
                name.isEmpty() -> kind
                name.contains(kind, ignoreCase = true) -> name
                else -> "$name ($kind)"
            }
        }

        fun typeLabel(type: Int): String = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in microphone"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired headphones"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, TYPE_BLE_HEADSET -> "Bluetooth"
            AudioDeviceInfo.TYPE_HDMI -> "HDMI"
            AudioDeviceInfo.TYPE_TELEPHONY -> "Telephony"
            AudioDeviceInfo.TYPE_FM_TUNER -> "FM tuner"
            AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "Remote submix"
            AudioDeviceInfo.TYPE_DOCK -> "Dock"
            AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL -> "Line in"
            else -> "Audio input"
        }

        private fun rank(type: Int): Int = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> 0
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> 1
            AudioDeviceInfo.TYPE_USB_HEADSET -> 2
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> 3
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, TYPE_BLE_HEADSET -> 4
            else -> 5
        }
    }
}
