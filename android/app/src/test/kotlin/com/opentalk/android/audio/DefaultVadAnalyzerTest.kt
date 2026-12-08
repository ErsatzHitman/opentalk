package com.opentalk.android.audio

import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.VadStats
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Port of the unit tests of `audio/vad.rs`. */
class DefaultVadAnalyzerTest {
    private val vad = DefaultVadAnalyzer()

    private fun tone(ms: Int, amp: Double): ShortArray =
        ShortArray(16 * ms) { (amp * 32767.0 * sin(2.0 * PI * 220.0 * it / 16_000.0)).toInt().toShort() }

    private fun silence(ms: Int) = ShortArray(16 * ms)

    private fun noise(ms: Int, amp: Double, seed: Long): ShortArray {
        var x = seed * 6364136223846793005L + 1442695040888963407L
        return ShortArray(16 * ms) {
            x = x * 6364136223846793005L + 1442695040888963407L
            ((((x ushr 33).toDouble() / (1L shl 31).toDouble()) - 0.5) * 2.0 * amp * 32767.0).toInt().toShort()
        }
    }

    private fun pcm(vararg parts: ShortArray): ShortArray = parts.reduce { a, b -> a + b }

    @Test
    fun `digital silence has no speech`() {
        val s = vad.analyze(pcm(silence(2000)))
        assertEquals(0, s.speechMs)
        assertNull(s.firstSpeechMs)
        assertNull(s.lastSpeechMs)
        assertTrue(s.isSilent)
    }

    @Test
    fun `empty audio is safe`() {
        assertEquals(VadStats(0, null, null), vad.analyze(ShortArray(0)))
        assertTrue(vad.trim(PcmAudio(ShortArray(0)), 150).samples.isEmpty())
    }

    @Test
    fun `quiet noise is not speech`() {
        assertEquals(0, vad.analyze(noise(1500, 0.002, 1)).speechMs)
    }

    @Test
    fun `tone between silence is located`() {
        val s = vad.analyze(pcm(silence(500), tone(1000, 0.3), silence(700)))
        assertEquals(500L, s.firstSpeechMs)
        assertEquals(1500L, s.lastSpeechMs)
        assertEquals(1000L, s.speechMs)
        assertFalse(s.isSilent)
    }

    @Test
    fun `a 100 ms burst is silent, a 300 ms burst is speech`() {
        assertTrue(vad.analyze(pcm(silence(500), tone(100, 0.3), silence(500))).isSilent)
        assertFalse(vad.analyze(pcm(silence(500), tone(300, 0.3), silence(500))).isSilent)
    }

    @Test
    fun `short pause inside speech counts (hangover bridging)`() {
        assertEquals(1000L, vad.analyze(pcm(tone(400, 0.3), silence(200), tone(400, 0.3))).speechMs)
        // exactly the 300 ms hangover is still bridged
        assertEquals(1100L, vad.analyze(pcm(tone(400, 0.3), silence(300), tone(400, 0.3))).speechMs)
    }

    @Test
    fun `long pause inside speech is excluded`() {
        val s = vad.analyze(pcm(tone(400, 0.3), silence(800), tone(400, 0.3)))
        assertEquals(800L, s.speechMs)
        assertEquals(0L, s.firstSpeechMs)
        assertEquals(1600L, s.lastSpeechMs)
    }

    @Test
    fun `low peak hum is not speech`() {
        // rms 0.0035 but peak only 0.005: fails the peak requirement
        assertEquals(0, vad.analyze(tone(1000, 0.005)).speechMs)
    }

    @Test
    fun `noise floor between words does not extend speech`() {
        val s = vad.analyze(pcm(noise(800, 0.001, 7), tone(500, 0.2), noise(800, 0.001, 9)))
        assertEquals(500L, s.speechMs)
        assertEquals(800L, s.firstSpeechMs)
    }

    @Test
    fun `trim keeps padding both sides`() {
        val t = vad.trim(PcmAudio(pcm(silence(1000), tone(500, 0.3), silence(1000))), 150)
        assertEquals(150L + 500 + 150, t.durationMs)
        val first = vad.analyze(t.samples).firstSpeechMs!!
        assertTrue("$first", first in 130..150)
    }

    @Test
    fun `trim clamps at the edges`() {
        val a = PcmAudio(pcm(silence(60), tone(500, 0.3), silence(60)))
        assertEquals(a.samples.size, vad.trim(a, 150).samples.size)
    }

    @Test
    fun `trim without speech returns the input`() {
        val a = PcmAudio(silence(1000))
        assertSame(a, vad.trim(a, 150))
        assertArrayEquals(a.samples, vad.trim(a, 150).samples)
    }

    @Test
    fun `trim with zero padding cuts exactly`() {
        assertEquals(200L, vad.trim(PcmAudio(pcm(silence(400), tone(200, 0.3), silence(400))), 0).durationMs)
    }

    @Test
    fun `a sliver of a final frame is ignored`() {
        // 500 ms of tone plus 5 ms (less than half a frame) of loud tail: the tail is not analysed
        val a = pcm(silence(100), tone(500, 0.3), silence(200), tone(5, 0.3))
        assertEquals(500L, vad.analyze(a).speechMs)
    }

    @Test
    fun `thresholds match vad rs`() {
        assertEquals(20L, DefaultVadAnalyzer.FRAME_MS)
        assertEquals(0.003f, DefaultVadAnalyzer.SPEECH_RMS, 0f)
        assertEquals(0.02f, DefaultVadAnalyzer.SPEECH_PEAK, 0f)
        assertEquals(300L, DefaultVadAnalyzer.HANGOVER_MS)
    }
}
