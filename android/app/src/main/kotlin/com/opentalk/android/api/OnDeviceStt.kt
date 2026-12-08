package com.opentalk.android.api

import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.Transcript

/** FED = API 33+ with EXTRA_AUDIO_SOURCE, LIVE = the recognizer owns the mic. */
enum class OnDeviceMode { UNAVAILABLE, FED, LIVE }

interface OnDeviceStt {
    val mode: OnDeviceMode

    /** FED. */
    suspend fun transcribe(audio: PcmAudio, language: String?, hints: List<String>): Transcript

    /**
     * LIVE: [onEnded] is invoked once (any thread) when the recognizer finished by itself (silence endpoint,
     * results, or error); the controller then dispatches Input.EngineFinished.
     */
    suspend fun startLive(language: String?, hints: List<String>, onLevel: (Float) -> Unit, onEnded: () -> Unit)

    /** LIVE, returns the final text (already available after onEnded, else waits <= 3 s); throws SttException. */
    suspend fun stopLive(): String
    fun cancelLive()
}
