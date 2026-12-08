package com.opentalk.android.stt.providers

import com.opentalk.android.api.SttProvider
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.SttCredentials
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import com.opentalk.android.model.SttOptions
import com.opentalk.android.model.SttProviderId
import com.opentalk.android.model.Transcript

/** Tinfoil speech-to-text (Package 2). */
class TinfoilProvider : SttProvider {
    override val id: SttProviderId = SttProviderId.TINFOIL

    override suspend fun transcribe(wav: ByteArray, opts: SttOptions, creds: SttCredentials, cfg: OtConfig): Transcript =
        throw SttException(SttErrorCode.NOT_CONFIGURED, "Tinfoil transcription is not implemented yet.")
}
