package com.opentalk.android.audio

import com.opentalk.android.api.AudioCapture
import com.opentalk.android.api.CaptureSink
import com.opentalk.android.api.ConfigRepository
import com.opentalk.android.api.MicDeviceLister
import com.opentalk.android.util.OtLog

/**
 * Resolves the saved microphone choice to the id the framework uses right now. `AudioDeviceInfo.id` is not stable
 * across a reconnect or a reboot, so the config stores a key (type + name + address, see [MicDevices.keyOf]) and this
 * wrapper looks it up on every start; the id the caller passes is only the fallback of a config saved without a key. An
 * input that is no longer present means the default device (logged), never another device that inherited the id.
 */
class KeyedMicCapture(
    private val inner: AudioCapture,
    private val config: ConfigRepository,
    private val devices: MicDeviceLister,
) : AudioCapture by inner {
    override suspend fun start(deviceId: Int?, discardLeadingMs: Long, sink: CaptureSink, timeoutMs: Long) {
        val key = config.snapshot().micDeviceKey
        val id = if (key == null) {
            deviceId
        } else {
            val list = try {
                devices.list()
            } catch (e: RuntimeException) {
                emptyList()
            }
            MicDevices.resolveId(key, deviceId, list).also { if (it == null) OtLog.w(TAG, "the chosen microphone is not present; using the default") }
        }
        inner.start(id, discardLeadingMs, sink, timeoutMs)
    }

    private companion object {
        const val TAG = "KeyedMicCapture"
    }
}
