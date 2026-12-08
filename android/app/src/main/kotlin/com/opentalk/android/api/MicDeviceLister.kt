package com.opentalk.android.api

/**
 * id = AudioDeviceInfo.id (dynamic: reassigned across reconnects and reboots), type = AudioDeviceInfo.TYPE_*,
 * key = the stable identity (type + product name + address) a saved choice is matched by.
 */
data class MicDevice(val id: Int, val label: String, val type: Int, val key: String = "")

/** Implemented by P4 `MicDevices` (GET_DEVICES_INPUTS), consumed by P8. */
interface MicDeviceLister {
    fun list(): List<MicDevice>
}
