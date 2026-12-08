package com.opentalk.android.audio

import com.opentalk.android.api.VadAnalyzer
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.SAMPLE_RATE
import com.opentalk.android.model.VadStats
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Port of `audio/vad.rs` (OpenWhispr `localSpeechGate.js` thresholds). A 20 ms frame is speech when
 * `rms >= 0.003 && peak >= 0.02` (full scale 1.0). Pauses of up to 300 ms between two speech frames count as speech.
 * [trim] keeps `padMs` around the speech and returns the input unchanged when there is none.
 */
class DefaultVadAnalyzer : VadAnalyzer {
    override fun analyze(pcm: ShortArray): VadStats {
        if (pcm.isEmpty()) return NO_SPEECH
        val frameLen = max(SAMPLE_RATE.toLong() * FRAME_MS / 1000, 1).toInt()
        val speech = BooleanArray(pcm.size / frameLen + 1)
        var frames = 0
        var start = 0
        while (start < pcm.size) {
            val end = min(start + frameLen, pcm.size)
            // Ignore a sliver of a final frame: its statistics are not comparable.
            if (end - start < frameLen / 2 && frames > 0) break
            speech[frames++] = isSpeech(pcm, start, end)
            start = end
        }
        var first = -1
        var last = -1
        for (i in 0 until frames) {
            if (speech[i]) {
                if (first < 0) first = i
                last = i
            }
        }
        if (first < 0) return NO_SPEECH

        // Count speech frames plus short gaps that sit between two speech frames.
        val hang = (HANGOVER_MS / FRAME_MS).toInt()
        var counted = 0
        var gap = 0
        for (i in first..last) {
            if (speech[i]) {
                counted += 1
                if (gap <= hang) counted += gap
                gap = 0
            } else {
                gap += 1
            }
        }
        val totalMs = pcm.size * 1000L / SAMPLE_RATE
        return VadStats(
            speechMs = counted * FRAME_MS,
            firstSpeechMs = first * FRAME_MS,
            lastSpeechMs = min((last + 1L) * FRAME_MS, totalMs),
        )
    }

    override fun trim(pcm: PcmAudio, padMs: Long): PcmAudio {
        val stats = analyze(pcm.samples)
        val first = stats.firstSpeechMs ?: return pcm
        val last = stats.lastSpeechMs ?: return pcm
        val perMs = SAMPLE_RATE.toLong()
        val start = (max(first - padMs, 0) * perMs / 1000).toInt()
        val end = min(((last + padMs) * perMs / 1000), pcm.samples.size.toLong()).toInt()
        if (start == 0 && end == pcm.samples.size) return pcm
        return PcmAudio(pcm.samples.copyOfRange(min(start, end), end))
    }

    private fun isSpeech(pcm: ShortArray, from: Int, to: Int): Boolean {
        var sum = 0.0
        var peak = 0
        for (i in from until to) {
            val v = pcm[i].toInt()
            sum += v.toDouble() * v.toDouble()
            peak = max(peak, abs(v))
        }
        val rms = sqrt(sum / max(to - from, 1)) / 32768.0
        return rms.toFloat() >= SPEECH_RMS && peak.toFloat() / 32768f >= SPEECH_PEAK
    }

    companion object {
        const val FRAME_MS = 20L
        const val SPEECH_RMS = 0.003f
        const val SPEECH_PEAK = 0.02f

        /** Longest pause between speech frames still treated as part of the speech. */
        const val HANGOVER_MS = 300L
        private val NO_SPEECH = VadStats(speechMs = 0, firstSpeechMs = null, lastSpeechMs = null)
    }
}
