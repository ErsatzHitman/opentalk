package com.opentalk.android.stt

import com.opentalk.android.model.SAMPLE_RATE
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Canonical 44-byte-header PCM16 mono 16 kHz WAV encoder / decoder (Package 2). */
object Wav {
    const val HEADER_BYTES = 44

    /** `RIFF` size `WAVE` `fmt ` 16, PCM, mono, 16 kHz, byte rate 32000, block align 2, 16 bits, `data` size, samples (little endian). */
    fun encode(samples: ShortArray): ByteArray {
        val dataLen = samples.size * 2
        val buf = ByteBuffer.allocate(HEADER_BYTES + dataLen).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataLen)
        buf.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1) // PCM
        buf.putShort(1) // mono
        buf.putInt(SAMPLE_RATE)
        buf.putInt(SAMPLE_RATE * 2)
        buf.putShort(2)
        buf.putShort(16)
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataLen)
        buf.asShortBuffer().put(samples)
        return buf.array()
    }

    /**
     * Reads a PCM16 mono 16 kHz WAV (any chunk layout: `fmt ` and `data` are found by walking the chunks). Null for
     * anything else (other rate, stereo, 8/24-bit, not RIFF/WAVE, no `data` chunk). A `data` length that overruns
     * the file is clamped to the bytes present.
     */
    fun decode(bytes: ByteArray): ShortArray? {
        if (bytes.size < 12 || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" || String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var rate = 0
        var channels = 0
        var bits = 0
        var format = 0
        var haveFmt = false
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val len = buf.getInt(pos + 4).toLong() and 0xFFFF_FFFFL
            val body = pos + 8
            if (id == "fmt " && body + 16 <= bytes.size) {
                format = buf.getShort(body).toInt() and 0xFFFF
                channels = buf.getShort(body + 2).toInt() and 0xFFFF
                rate = buf.getInt(body + 4)
                bits = buf.getShort(body + 14).toInt() and 0xFFFF
                haveFmt = true
            } else if (id == "data") {
                // WAVE_FORMAT_EXTENSIBLE (0xFFFE) carries PCM too; accept it with the same 16-bit mono layout.
                if (!haveFmt || (format != 1 && format != 0xFFFE) || channels != 1 || bits != 16 || rate != SAMPLE_RATE) return null
                val end = minOf(body.toLong() + len, bytes.size.toLong()).toInt()
                val count = (end - body) / 2
                val out = ShortArray(count)
                buf.position(body)
                buf.asShortBuffer().get(out)
                return out
            }
            val next = body.toLong() + len + (len and 1L)
            if (next > bytes.size) return null
            pos = next.toInt()
        }
        return null
    }
}
