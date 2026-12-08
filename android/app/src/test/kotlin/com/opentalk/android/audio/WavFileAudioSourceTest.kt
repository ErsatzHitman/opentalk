package com.opentalk.android.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WavFileAudioSourceTest {
    /** Virtual time: `sleepNanos` advances the clock and records the waits. */
    private class VirtualPacer : Pacer {
        var now = 1_000_000L
        val sleeps = ArrayList<Long>()
        override fun nowNanos() = now
        override fun sleepNanos(nanos: Long) {
            sleeps += nanos
            now += nanos
        }
    }

    private fun wav(rate: Int, samples: ShortArray, channels: Int = 1, extraChunk: Boolean = false): ByteArray {
        val dataLen = samples.size * 2
        val bb = ByteBuffer.allocate(44 + dataLen + 16).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray()).putInt(0).put("WAVE".toByteArray())
        if (extraChunk) bb.put("LIST".toByteArray()).putInt(4).put("abcd".toByteArray())
        bb.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort()).putInt(rate)
            .putInt(rate * 2 * channels).putShort((2 * channels).toShort()).putShort(16)
        bb.put("data".toByteArray()).putInt(dataLen)
        for (s in samples) bb.putShort(s)
        return bb.array().copyOf(bb.position())
    }

    private fun tone(rate: Int, hz: Double, ms: Int, amp: Int = 12_000) =
        ShortArray(rate * ms / 1000) { (amp * sin(2 * PI * hz * it / rate)).toInt().toShort() }

    @Test
    fun `decodes mono pcm16 and skips unknown chunks`() {
        val s = shortArrayOf(1, -2, 300, -400)
        val clip = WavFileAudioSource.decode(wav(22_050, s, extraChunk = true))
        assertEquals(22_050, clip.rate)
        assertArrayEquals(s, clip.samples)
    }

    @Test
    fun `stereo is averaged`() {
        val clip = WavFileAudioSource.decode(wav(16_000, shortArrayOf(100, 300, -50, 50), channels = 2))
        assertArrayEquals(shortArrayOf(200, 0), clip.samples)
    }

    @Test
    fun `a data chunk longer than the file is clamped`() {
        val b = wav(16_000, shortArrayOf(1, 2, 3, 4))
        ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).putInt(40, 0xFFFFFFF0.toInt()) // streaming writer
        assertArrayEquals(shortArrayOf(1, 2, 3, 4), WavFileAudioSource.decode(b).samples.copyOf(4))
    }

    @Test
    fun `rejects what it cannot play`() {
        for (bad in listOf(ByteArray(0), "RIFFxxxxWAVE".toByteArray(), ByteArray(64) { 7 })) {
            try {
                WavFileAudioSource.decode(bad)
                fail()
            } catch (_: IllegalArgumentException) {
            }
        }
        val eightBit = wav(16_000, shortArrayOf(1, 2))
        ByteBuffer.wrap(eightBit).order(ByteOrder.LITTLE_ENDIAN).putShort(34, 8)
        try {
            WavFileAudioSource.decode(eightBit)
            fail()
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `plays in real time in 20 ms chunks`() {
        val pacer = VirtualPacer()
        val pcm = ShortArray(16_000) { (it % 1000).toShort() } // 1 s
        val src = WavFileAudioSource(pcm, pacer)
        assertEquals(16_000, src.sampleRate)
        assertFalse(src.silenceProbeApplies)
        val t0 = pacer.now
        src.start()
        val buf = ShortArray(1_000)
        var total = 0
        val got = ArrayList<Short>()
        repeat(50) {
            val n = src.read(buf, 0, buf.size)
            assertEquals("a read never returns more than 20 ms", 320, n)
            got += buf.take(n)
            total += n
        }
        assertEquals(16_000, total)
        assertArrayEquals(pcm, got.toShortArray())
        // 50 chunks of 320 samples = exactly one second of wall clock
        val elapsedMs = (pacer.now - t0) / 1_000_000.0
        assertEquals(1_000.0, elapsedMs, 20.5)
        // chunk k becomes available at (k+1) * 20 ms
        assertTrue(pacer.sleeps.first() in 19_000_000L..20_000_000L)
    }

    @Test
    fun `a slow reader is not delayed further`() {
        val pacer = VirtualPacer()
        val src = WavFileAudioSource(ShortArray(16_000), pacer)
        src.start()
        pacer.now += 500_000_000L // the consumer was away for 500 ms
        pacer.sleeps.clear()
        val buf = ShortArray(320)
        repeat(20) { src.read(buf, 0, 320) }
        assertTrue("catching up needs no sleeping", pacer.sleeps.isEmpty())
    }

    @Test
    fun `after the clip it keeps delivering paced digital silence until stopped`() {
        val pacer = VirtualPacer()
        val src = WavFileAudioSource(ShortArray(320) { 5 }, pacer)
        src.start()
        val buf = ShortArray(320)
        assertEquals(320, src.read(buf, 0, 320))
        assertTrue(buf.all { it.toInt() == 5 })
        assertEquals(320, src.read(buf, 0, 320))
        assertTrue(buf.all { it.toInt() == 0 })
        src.stop()
        assertEquals(AudioSource.ERROR_INVALID_OPERATION, src.read(buf, 0, 320))
        src.release()
    }

    @Test
    fun `a clip that ends mid chunk is padded with zeros`() {
        val src = WavFileAudioSource(ShortArray(400) { 9 }, VirtualPacer())
        src.start()
        val buf = ShortArray(320)
        src.read(buf, 0, 320)
        src.read(buf, 0, 320)
        assertEquals(9, buf[79].toInt())
        assertEquals(0, buf[80].toInt())
    }

    @Test
    fun `a 48 kHz clip is converted to 16 kHz keeping a 1 kHz tone`() {
        val src = WavFileAudioSource.fromWav(wav(48_000, tone(48_000, 1_000.0, 1_000)), VirtualPacer())
        assertEquals(16_000, src.sampleRate)
        assertEquals(1_000L, src.clipMs)
        val pacer = VirtualPacer()
        val s2 = WavFileAudioSource.fromWav(wav(48_000, tone(48_000, 1_000.0, 1_000)), pacer)
        s2.start()
        val all = ArrayList<Short>()
        val buf = ShortArray(320)
        repeat(50) { all += buf.take(s2.read(buf, 0, 320)) }
        val mid = all.subList(2_000, 14_000)
        val rms = Math.sqrt(mid.sumOf { it.toDouble() * it } / mid.size)
        assertEquals(12_000 / Math.sqrt(2.0), rms, 12_000 / Math.sqrt(2.0) * 0.02)
    }

    @Test
    fun `a 44_1 kHz clip keeps its duration`() {
        val clip = WavFileAudioSource.decode(wav(44_100, tone(44_100, 440.0, 2_000)))
        val out = WavFileAudioSource.to16k(clip)
        assertTrue("${out.size}", abs(out.size - 32_000) <= 4)
    }

    @Test
    fun `16 kHz clips are used as they are`() {
        val s = tone(16_000, 300.0, 100)
        assertArrayEquals(s, WavFileAudioSource.to16k(WavFileAudioSource.Clip(16_000, s)))
    }

    @Test
    fun `fromFile reads a file`() {
        val f = java.io.File.createTempFile("inject", ".wav")
        try {
            f.writeBytes(wav(16_000, tone(16_000, 300.0, 200)))
            assertEquals(200L, WavFileAudioSource.fromFile(f).clipMs)
        } finally {
            f.delete()
        }
    }
}
