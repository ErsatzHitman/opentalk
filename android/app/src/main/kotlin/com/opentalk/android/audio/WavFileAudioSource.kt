package com.opentalk.android.audio

import com.opentalk.android.model.SAMPLE_RATE
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/** Time seam of the injected source, so the real-time pacing is testable without sleeping. */
interface Pacer {
    fun nowNanos(): Long
    fun sleepNanos(nanos: Long)

    object System : Pacer {
        override fun nowNanos(): Long = java.lang.System.nanoTime()
        override fun sleepNanos(nanos: Long) {
            if (nanos > 0) Thread.sleep(nanos / 1_000_000L, (nanos % 1_000_000L).toInt())
        }
    }
}

/**
 * Debug-only injected audio (PLAN 9): plays a PCM16 WAV in real time instead of the microphone, in 20 ms chunks, so the
 * meter, VAD, caps and the leading discard behave exactly as with a microphone. The file may have any sample rate (and
 * 1 or 2 channels, averaged); it is converted to 16 kHz up front with [Resampler]. When the file ends the "microphone"
 * keeps delivering digital silence, paced the same way, until [stop] (a quiet room after the speaker finished; port of
 * desktop `inject_wav`).
 *
 * It bypasses the OS silencing, so [silenceProbeApplies] is false (a clip may start with exact zeros).
 */
class WavFileAudioSource(
    samples16k: ShortArray,
    private val pacer: Pacer = Pacer.System,
) : AudioSource {
    private val data = samples16k
    override val sampleRate: Int = SAMPLE_RATE
    override val silenceProbeApplies: Boolean = false

    @Volatile
    private var stopped = false
    private var startNanos = 0L
    private var delivered = 0L // samples handed out so far (16 kHz), including the trailing silence

    /** Duration of the injected clip in milliseconds (without the trailing silence). */
    val clipMs: Long get() = data.size * 1000L / SAMPLE_RATE

    override fun start() {
        startNanos = pacer.nowNanos()
        delivered = 0
    }

    override fun read(buffer: ShortArray, offset: Int, size: Int): Int {
        if (stopped) return AudioSource.ERROR_INVALID_OPERATION
        val n = min(size, CHUNK)
        // A device delivers a chunk once it has been recorded: wait until its last sample is "in the past".
        val due = startNanos + (delivered + n) * 1_000_000_000L / SAMPLE_RATE
        val wait = due - pacer.nowNanos()
        if (wait > 0) pacer.sleepNanos(wait)
        if (stopped) return AudioSource.ERROR_INVALID_OPERATION
        val from = delivered
        for (i in 0 until n) {
            val idx = from + i
            buffer[offset + i] = if (idx < data.size) data[idx.toInt()] else 0
        }
        delivered += n
        return n
    }

    override fun stop() {
        stopped = true
    }

    override fun release() {
        stopped = true
    }

    /** A decoded clip: mono PCM16 at its own [rate]. */
    class Clip(val rate: Int, val samples: ShortArray)

    companion object {
        /** 20 ms at 16 kHz. */
        const val CHUNK = 320

        /** Name of the injection file in `filesDir` (PLAN 9). */
        const val FILE_NAME = "inject.wav"

        /** Reads and decodes [file]; the result plays at 16 kHz. Throws [IllegalArgumentException] for an unusable file. */
        fun fromFile(file: File, pacer: Pacer = Pacer.System): WavFileAudioSource = fromWav(file.readBytes(), pacer)

        fun fromWav(bytes: ByteArray, pacer: Pacer = Pacer.System): WavFileAudioSource =
            WavFileAudioSource(to16k(decode(bytes)), pacer)

        /** Converts a clip to 16 kHz mono with [Resampler] (a no-op at 16 kHz). */
        fun to16k(clip: Clip): ShortArray {
            val r = Resampler.create(clip.rate, SAMPLE_RATE) ?: return clip.samples
            val body = r.processShorts(clip.samples)
            val tail = r.finishShorts()
            return body + tail
        }

        /**
         * Minimal RIFF/WAVE decoder: PCM (format 1) or WAVE_FORMAT_EXTENSIBLE with 16-bit samples, 1 or 2 channels.
         * Unknown chunks are skipped; a data chunk longer than the file is clamped (streaming writers leave 0 / -1).
         */
        fun decode(bytes: ByteArray): Clip {
            require(bytes.size >= 12 && tag(bytes, 0) == "RIFF" && tag(bytes, 8) == "WAVE") { "not a RIFF/WAVE file" }
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            var pos = 12
            var rate = 0
            var channels = 0
            var bits = 0
            var format = 0
            while (pos + 8 <= bytes.size) {
                val id = tag(bytes, pos)
                val size = bb.getInt(pos + 4).toLong() and 0xFFFFFFFFL
                val body = pos + 8
                if (id == "fmt ") {
                    require(size >= 16 && body + 16 <= bytes.size) { "short fmt chunk" }
                    format = bb.getShort(body).toInt() and 0xFFFF
                    channels = bb.getShort(body + 2).toInt() and 0xFFFF
                    rate = bb.getInt(body + 4)
                    bits = bb.getShort(body + 14).toInt() and 0xFFFF
                    if (format == 0xFFFE && size >= 26 && body + 26 <= bytes.size) format = bb.getShort(body + 24).toInt() and 0xFFFF
                } else if (id == "data") {
                    require(format == 1) { "only PCM WAV is supported" }
                    require(bits == 16) { "only 16-bit WAV is supported" }
                    require(channels in 1..2) { "only mono or stereo WAV is supported" }
                    require(rate > 0) { "bad sample rate" }
                    val avail = (bytes.size - body).toLong()
                    val len = if (size == 0L || size > avail) avail else size
                    val frames = (len / (2L * channels)).toInt()
                    val out = ShortArray(frames)
                    for (i in 0 until frames) {
                        val at = body + i * 2 * channels
                        out[i] = if (channels == 1) {
                            bb.getShort(at)
                        } else {
                            ((bb.getShort(at) + bb.getShort(at + 2)) / 2).toShort()
                        }
                    }
                    return Clip(rate, out)
                }
                val next = body.toLong() + size + (size and 1L) // chunks are word aligned
                if (next > bytes.size) break
                pos = next.toInt()
            }
            throw IllegalArgumentException("no data chunk")
        }

        private fun tag(b: ByteArray, at: Int): String = String(b, at, 4, Charsets.US_ASCII)
    }
}
