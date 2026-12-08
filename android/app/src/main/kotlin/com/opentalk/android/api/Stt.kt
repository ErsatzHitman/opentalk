package com.opentalk.android.api

import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.SttCredentials
import com.opentalk.android.model.SttException
import com.opentalk.android.model.SttOptions
import com.opentalk.android.model.SttProviderId
import com.opentalk.android.model.Transcript

/** One per cloud provider, stateless. */
interface SttProvider {
    val id: SttProviderId

    /** Throws [SttException]. */
    suspend fun transcribe(wav: ByteArray, opts: SttOptions, creds: SttCredentials, cfg: OtConfig): Transcript
}

/** Dispatch: caps, streaming-only check, echo filter, key lookup. */
interface SttService {
    /** Throws [SttException]. */
    suspend fun transcribe(audio: PcmAudio, cfg: OtConfig): Transcript

    /** null = OK; a NOT_CONFIGURED style failure otherwise. */
    fun preflight(cfg: OtConfig): SttException?
    fun prewarm(cfg: OtConfig)

    /** Settings "Test transcription". */
    suspend fun testSample(cfg: OtConfig, sampleWav: ByteArray): Transcript
}
