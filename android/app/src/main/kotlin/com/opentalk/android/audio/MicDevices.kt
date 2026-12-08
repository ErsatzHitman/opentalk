package com.opentalk.android.audio

import android.content.Context
import com.opentalk.android.api.MicDevice
import com.opentalk.android.api.MicDeviceLister

/** Lists `AudioManager.getDevices(GET_DEVICES_INPUTS)` (Package 4). */
@Suppress("unused") // P0 stub: the context is used by Package 4
class MicDevices(private val context: Context) : MicDeviceLister {
    override fun list(): List<MicDevice> = emptyList()
}
