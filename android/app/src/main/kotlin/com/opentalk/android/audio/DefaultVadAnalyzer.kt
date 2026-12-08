package com.opentalk.android.audio

import com.opentalk.android.api.VadAnalyzer
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.VadStats

/** Port of `audio/vad.rs` (Package 4). The P0 stub reports silence and keeps the audio untouched. */
class DefaultVadAnalyzer : VadAnalyzer {
    override fun analyze(pcm: ShortArray): VadStats = VadStats(speechMs = 0, firstSpeechMs = null, lastSpeechMs = null)
    override fun trim(pcm: PcmAudio, padMs: Long): PcmAudio = pcm
}
