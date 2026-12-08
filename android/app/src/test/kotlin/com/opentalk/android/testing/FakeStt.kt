package com.opentalk.android.testing

import com.opentalk.android.api.OnDeviceMode
import com.opentalk.android.api.OnDeviceStt
import com.opentalk.android.api.SttProvider
import com.opentalk.android.api.SttService
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.SttCredentials
import com.opentalk.android.model.SttException
import com.opentalk.android.model.SttOptions
import com.opentalk.android.model.SttProviderId
import com.opentalk.android.model.Transcript

/** Scriptable [SttService]: set `result` or `failure`; `preflightFailure` is returned by `preflight`. */
class FakeSttService : SttService {
    var result: Transcript = Transcript("hello world", null, "fake", "fake-model")
    var failure: SttException? = null
    var preflightFailure: SttException? = null
    val transcribed = mutableListOf<PcmAudio>()
    var prewarmCount = 0
        private set

    override suspend fun transcribe(audio: PcmAudio, cfg: OtConfig): Transcript {
        transcribed += audio
        failure?.let { throw it }
        return result
    }

    override fun preflight(cfg: OtConfig): SttException? = preflightFailure
    override fun prewarm(cfg: OtConfig) { prewarmCount++ }

    override suspend fun testSample(cfg: OtConfig, sampleWav: ByteArray): Transcript {
        failure?.let { throw it }
        return result
    }
}

class FakeSttProvider(override val id: SttProviderId = SttProviderId.OPENAI) : SttProvider {
    var result: Transcript = Transcript("hello world", null, id.wire, "fake-model")
    var failure: SttException? = null
    val calls = mutableListOf<Triple<ByteArray, SttOptions, SttCredentials>>()

    override suspend fun transcribe(wav: ByteArray, opts: SttOptions, creds: SttCredentials, cfg: OtConfig): Transcript {
        calls += Triple(wav, opts, creds)
        failure?.let { throw it }
        return result
    }
}

/** Scriptable [OnDeviceStt]; `endLive()` simulates the recognizer finishing by itself. */
class FakeOnDeviceStt(override var mode: OnDeviceMode = OnDeviceMode.UNAVAILABLE) : OnDeviceStt {
    var transcript: Transcript = Transcript("on device", null, "on-device", "android")
    var liveText: String = "on device live"
    var failure: SttException? = null
    private var onEnded: (() -> Unit)? = null
    var cancelled = false
        private set

    override suspend fun transcribe(audio: PcmAudio, language: String?, hints: List<String>): Transcript {
        failure?.let { throw it }
        return transcript
    }

    override suspend fun startLive(language: String?, hints: List<String>, onLevel: (Float) -> Unit, onEnded: () -> Unit) {
        failure?.let { throw it }
        this.onEnded = onEnded
    }

    override suspend fun stopLive(): String {
        failure?.let { throw it }
        return liveText
    }

    override fun cancelLive() { cancelled = true }

    fun endLive() { onEnded?.invoke() }
}
