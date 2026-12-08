package com.opentalk.android.model

const val SAMPLE_RATE = 16_000
const val MIN_SPEECH_MS = 120L
const val MAX_RECORDING_MS = 5 * 60 * 1000L
const val TRIM_PAD_MS = 150L
const val START_TIMEOUT_MS = 5_000L      // AudioCapture.start deadline (desktop START_TIMEOUT)
const val SILENCE_PROBE_MS = 300L        // all-zero PCM for this long right after the recorder starts = silenced by the OS

class PcmAudio(val samples: ShortArray) {                // 16 kHz mono PCM16
    val durationMs: Long get() = samples.size * 1000L / SAMPLE_RATE
    val isEmpty: Boolean get() = samples.isEmpty()
    val wavByteSize: Int get() = samples.size * 2 + 44
}

data class VadStats(val speechMs: Long, val firstSpeechMs: Long?, val lastSpeechMs: Long?) {
    val isSilent: Boolean get() = firstSpeechMs == null || speechMs < MIN_SPEECH_MS
}

data class CapturedAudio(val pcm: PcmAudio, val deviceLost: Boolean)
