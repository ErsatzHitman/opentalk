package com.opentalk.android.stt

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WavTest {
    private fun le(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    @Test
    fun headerBytesAreCanonical() {
        val wav = Wav.encode(shortArrayOf(0, 1000, -1000, Short.MAX_VALUE, Short.MIN_VALUE))
        val b = le(wav)
        assertEquals(44 + 10, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals(36 + 10, b.getInt(4))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals(16, b.getInt(16))
        assertEquals(1, b.getShort(20).toInt()) // PCM
        assertEquals(1, b.getShort(22).toInt()) // mono
        assertEquals(16_000, b.getInt(24))
        assertEquals(32_000, b.getInt(28)) // byte rate
        assertEquals(2, b.getShort(32).toInt()) // block align
        assertEquals(16, b.getShort(34).toInt()) // bits
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        assertEquals(10, b.getInt(40))
    }

    @Test
    fun samplesAreLittleEndian() {
        val wav = Wav.encode(shortArrayOf(0x0102, -2))
        assertEquals(0x02, wav[44].toInt())
        assertEquals(0x01, wav[45].toInt())
        assertEquals(0xFE, wav[46].toInt() and 0xFF)
        assertEquals(0xFF, wav[47].toInt() and 0xFF)
    }

    @Test
    fun roundTripsExtremeSamples() {
        val samples = shortArrayOf(0, 1000, -1000, Short.MAX_VALUE, Short.MIN_VALUE)
        assertArrayEquals(samples, Wav.decode(Wav.encode(samples)))
    }

    @Test
    fun zeroSamplesGiveJustTheHeader() {
        val wav = Wav.encode(ShortArray(0))
        assertEquals(44, wav.size)
        assertEquals(0, le(wav).getInt(40))
        assertEquals(36, le(wav).getInt(4))
        assertEquals(0, Wav.decode(wav)!!.size)
    }

    @Test
    fun sizeMatchesPcmAudioWavByteSize() {
        val pcm = com.opentalk.android.model.PcmAudio(ShortArray(123))
        assertEquals(pcm.wavByteSize, Wav.encode(pcm.samples).size)
    }

    @Test
    fun decodeRejectsOtherFormats() {
        assertNull(Wav.decode(ByteArray(0)))
        assertNull(Wav.decode("RIFFxxxxWAVE".toByteArray()))
        assertNull(Wav.decode(ByteArray(64)))
        val stereo = Wav.encode(shortArrayOf(1, 2)).also { le(it).putShort(22, 2) }
        assertNull(Wav.decode(stereo))
        val rate = Wav.encode(shortArrayOf(1, 2)).also { le(it).putInt(24, 44_100) }
        assertNull(Wav.decode(rate))
        val bits = Wav.encode(shortArrayOf(1, 2)).also { le(it).putShort(34, 8) }
        assertNull(Wav.decode(bits))
        val notPcm = Wav.encode(shortArrayOf(1, 2)).also { le(it).putShort(20, 3) }
        assertNull(Wav.decode(notPcm))
    }

    @Test
    fun decodeSkipsUnknownChunksAndClampsAnOverlongDataChunk() {
        val plain = Wav.encode(shortArrayOf(5, 6, 7))
        // insert a LIST chunk (odd length, padded) between fmt and data
        val list = ByteBuffer.allocate(8 + 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("LIST".toByteArray()); putInt(3); put(byteArrayOf(1, 2, 3)); put(0)
        }.array()
        val withList = plain.copyOfRange(0, 36) + list + plain.copyOfRange(36, plain.size)
        assertArrayEquals(shortArrayOf(5, 6, 7), Wav.decode(withList))
        // data length larger than the file: clamp
        val lying = plain.copyOf().also { le(it).putInt(40, 1_000_000) }
        assertArrayEquals(shortArrayOf(5, 6, 7), Wav.decode(lying))
        // missing data chunk
        assertNull(Wav.decode(plain.copyOfRange(0, 36)))
        assertNotNull(Wav.decode(plain))
    }

    @Test
    fun decodesTheBundledTestSample() {
        // sample_tts.wav is the desktop tts_clean.wav: PCM16 mono 16 kHz with an 18-byte fmt chunk (46-byte header)
        val sample = java.io.File(com.opentalk.android.testing.Fixtures.testdataDir(), "../app/src/main/assets/sample_tts.wav")
        val bytes = sample.readBytes()
        val samples = Wav.decode(bytes)
        assertNotNull(samples)
        assertEquals((bytes.size - 46) / 2, samples!!.size)
    }
}
