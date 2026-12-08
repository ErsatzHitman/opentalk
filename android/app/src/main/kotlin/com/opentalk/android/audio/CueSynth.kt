package com.opentalk.android.audio

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin

/**
 * Pure port of `daemon/sound.rs` (OpenWhispr `dictationCues.js`): 44.1 kHz mono PCM16 sine cues. Start C5 523.25 then
 * E5 659.25 Hz, stop D5 587.33 then A4 440 Hz. Each note is 90 ms, notes start 115 ms apart (90 ms + 25 ms gap) after a
 * 5 ms lead; the gain starts at 0.0001, ramps linearly to 0.2 over 15 ms, then decays exponentially back to 0.0001 at
 * 90 ms; the oscillator stops 10 ms after the ramp ends.
 */
object CueSynth {
    const val SAMPLE_RATE = 44_100

    /** Desktop stores the frequencies as `f32`; the conversion is kept so the samples match bit for bit. */
    val START_NOTES: FloatArray = floatArrayOf(523.25f, 659.25f)
    val STOP_NOTES: FloatArray = floatArrayOf(587.33f, 440.0f)

    const val NOTE_DURATION = 0.09
    const val NOTE_GAP = 0.025
    const val NOTE_ATTACK = 0.015
    const val NOTE_TAIL = 0.01
    const val LEAD = 0.005
    const val MAX_GAIN = 0.2
    const val MIN_GAIN = 0.0001

    /** Seconds from "now" until the last sound of a cue with [noteCount] notes ends. */
    fun totalSeconds(noteCount: Int): Double =
        LEAD + (noteCount - 1) * (NOTE_DURATION + NOTE_GAP) + NOTE_DURATION + NOTE_TAIL

    /** How long the start cue sounds, in milliseconds (about 220). Used by the controller as the leading discard. */
    val startDurationMs: Long get() = Math.round(totalSeconds(START_NOTES.size) * 1000.0)

    fun startCue(): ShortArray = synth(START_NOTES, SAMPLE_RATE)
    fun stopCue(): ShortArray = synth(STOP_NOTES, SAMPLE_RATE)

    /** Mono PCM16 samples at [rate] for the given note frequencies (Hz). */
    fun synth(notes: FloatArray, rate: Int): ShortArray {
        if (notes.isEmpty() || rate <= 0) return ShortArray(0)
        val sr = rate.toDouble()
        val pitch = NOTE_DURATION + NOTE_GAP
        val total = LEAD + (notes.size - 1) * pitch + NOTE_DURATION + NOTE_TAIL
        val mix = DoubleArray(ceil(total * sr).toInt())
        val noteLen = roundHalfAway((NOTE_DURATION + NOTE_TAIL) * sr)
        for ((i, freq) in notes.withIndex()) {
            val first = roundHalfAway((LEAD + i * pitch) * sr)
            val w = 2.0 * PI * freq.toDouble()
            for (k in 0 until noteLen) {
                val idx = first + k
                if (idx >= mix.size) break
                val t = k / sr
                val gain = when {
                    t < NOTE_ATTACK -> MIN_GAIN + (MAX_GAIN - MIN_GAIN) * (t / NOTE_ATTACK)
                    t < NOTE_DURATION -> MAX_GAIN * (MIN_GAIN / MAX_GAIN).pow((t - NOTE_ATTACK) / (NOTE_DURATION - NOTE_ATTACK))
                    else -> MIN_GAIN
                }
                mix[idx] += sin(w * t) * gain
            }
        }
        return ShortArray(mix.size) { roundHalfAway(mix[it] * Short.MAX_VALUE).coerceIn(-32768, 32767).toShort() }
    }

    /** 44-byte RIFF/WAVE header + 16-bit mono PCM data (little endian). */
    fun wavBytes(samples: ShortArray, rate: Int): ByteArray {
        val dataLen = samples.size * 2
        val b = java.nio.ByteBuffer.allocate(44 + dataLen).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + dataLen).put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        b.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        b.put("data".toByteArray(Charsets.US_ASCII)).putInt(dataLen)
        for (s in samples) b.putShort(s)
        return b.array()
    }

    /** Rust `f64::round`: halves round away from zero (Kotlin's `Math.round` rounds them up). */
    private fun roundHalfAway(x: Double): Int = if (x < 0) -floor(-x + 0.5).toInt() else floor(x + 0.5).toInt()
}
