package com.opentalk.android.api

/** id = AudioDeviceInfo.id, type = AudioDeviceInfo.TYPE_*. */
data class MicDevice(val id: Int, val label: String, val type: Int)

/** Implemented by P4 `MicDevices` (GET_DEVICES_INPUTS), consumed by P8. */
interface MicDeviceLister {
    fun list(): List<MicDevice>
}
