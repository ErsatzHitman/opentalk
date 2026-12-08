package com.opentalk.android.ondevice

import com.opentalk.android.api.OnDeviceMode
import com.opentalk.android.model.SttErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnDeviceMappingTest {
    // --- language tags -------------------------------------------------------------------------------------

    @Test
    fun `auto and blank leave the language to the engine`() {
        assertNull(OnDeviceMapping.languageTag(null))
        assertNull(OnDeviceMapping.languageTag(""))
        assertNull(OnDeviceMapping.languageTag("  "))
        assertNull(OnDeviceMapping.languageTag("auto"))
        assertNull(OnDeviceMapping.languageTag("AUTO"))
    }

    @Test
    fun `codes with a region pass through as BCP 47`() {
        assertEquals("en-US", OnDeviceMapping.languageTag("en-US"))
        assertEquals("en-GB", OnDeviceMapping.languageTag("en-GB"))
        assertEquals("zh-CN", OnDeviceMapping.languageTag("zh-CN"))
        assertEquals("zh-TW", OnDeviceMapping.languageTag("zh-TW"))
        assertEquals("pt-PT", OnDeviceMapping.languageTag("pt_PT"))
    }

    @Test
    fun `bare languages get the recognizer's default region`() {
        assertEquals("en-US", OnDeviceMapping.languageTag("en"))
        assertEquals("de-DE", OnDeviceMapping.languageTag("de"))
        assertEquals("es-ES", OnDeviceMapping.languageTag("es"))
        assertEquals("fr-FR", OnDeviceMapping.languageTag("fr"))
        assertEquals("pt-BR", OnDeviceMapping.languageTag("pt"))
        assertEquals("ja-JP", OnDeviceMapping.languageTag("ja"))
        assertEquals("nb-NO", OnDeviceMapping.languageTag("no"))
        assertEquals("fil-PH", OnDeviceMapping.languageTag("tl"))
        assertEquals("de-DE", OnDeviceMapping.languageTag(" DE "))
    }

    @Test
    fun `an unknown code is passed on unchanged`() {
        assertEquals("xx", OnDeviceMapping.languageTag("xx"))
    }

    // --- error codes ---------------------------------------------------------------------------------------

    @Test
    fun `error codes map to the stt vocabulary`() {
        val expected = mapOf(
            1 to SttErrorCode.TIMEOUT,
            2 to SttErrorCode.UNREACHABLE,
            3 to SttErrorCode.UNAVAILABLE,
            4 to SttErrorCode.UNAVAILABLE,
            5 to SttErrorCode.OTHER,
            6 to SttErrorCode.NO_SPEECH,
            7 to SttErrorCode.NO_SPEECH,
            8 to SttErrorCode.UNAVAILABLE,
            9 to SttErrorCode.ACCESS_DENIED,
            10 to SttErrorCode.RATE_LIMITED,
            11 to SttErrorCode.UNAVAILABLE,
            12 to SttErrorCode.NOT_CONFIGURED,
            13 to SttErrorCode.NOT_CONFIGURED,
            14 to SttErrorCode.UNAVAILABLE,
            15 to SttErrorCode.UNAVAILABLE,
            0 to SttErrorCode.OTHER,
            99 to SttErrorCode.OTHER,
        )
        for ((code, want) in expected) assertEquals("error $code", want, OnDeviceMapping.mapError(code).code)
    }

    @Test
    fun `error messages are user facing and carry the code as detail only`() {
        val e = OnDeviceMapping.mapError(OnDeviceMapping.ERROR_NO_MATCH)
        assertEquals("No speech was recognized.", e.userMessage)
        assertEquals("speech recognizer error 7", e.detail)
        assertTrue(OnDeviceMapping.mapError(9).userMessage.contains("Microphone"))
    }

    // --- levels --------------------------------------------------------------------------------------------

    @Test
    fun `quiet rooms and bad input are exactly zero`() {
        assertEquals(0f, OnDeviceMapping.rmsDbToLevel(-2f), 0f)
        assertEquals(0f, OnDeviceMapping.rmsDbToLevel(-20f), 0f)
        assertEquals(0f, OnDeviceMapping.rmsDbToLevel(Float.NaN), 0f)
        assertEquals(0f, OnDeviceMapping.rmsDbToLevel(Float.NEGATIVE_INFINITY), 0f)
    }

    @Test
    fun `loud speech reaches the top and the curve is monotonic and bounded`() {
        assertEquals(1f, OnDeviceMapping.rmsDbToLevel(10f), 0f)
        assertEquals(1f, OnDeviceMapping.rmsDbToLevel(40f), 0f)
        var prev = 0f
        var db = -2f
        while (db <= 10f) {
            val l = OnDeviceMapping.rmsDbToLevel(db)
            assertTrue("$db dB -> $l", l in 0f..1f && l >= prev)
            prev = l
            db += 0.25f
        }
        val mid = OnDeviceMapping.rmsDbToLevel(6f)
        assertTrue("normal speech is clearly visible but not pinned: $mid", mid in 0.25f..0.9f)
    }

    // --- mode ----------------------------------------------------------------------------------------------

    @Test
    fun `mode decision never falls back to a possibly networked recognizer`() {
        assertEquals(OnDeviceMode.FED, OnDeviceMapping.decideMode(33, onDeviceAvailable = true))
        assertEquals(OnDeviceMode.FED, OnDeviceMapping.decideMode(36, onDeviceAvailable = true))
        // The default recognition service is usually a network recognizer: no LIVE for an engine labelled on-device.
        assertEquals(OnDeviceMode.UNAVAILABLE, OnDeviceMapping.decideMode(33, onDeviceAvailable = false))
        assertEquals(OnDeviceMode.UNAVAILABLE, OnDeviceMapping.decideMode(31, onDeviceAvailable = true))
        assertEquals(OnDeviceMode.UNAVAILABLE, OnDeviceMapping.decideMode(29, onDeviceAvailable = false))
    }

    @Test
    fun `segments are joined in order and blanks dropped`() {
        assertEquals("one two three", OnDeviceMapping.joinSegments(listOf(" one ", "", "two", "  ", "three")))
        assertEquals("", OnDeviceMapping.joinSegments(emptyList()))
    }

    @Test
    fun `unread speech is told from unread silence`() {
        val loud = ShortArray(4_800) { if (it % 2 == 0) 3_000 else -3_000 }
        val quiet = ShortArray(4_800)
        val audio = loud + quiet + loud
        // everything written: nothing unread
        assertFalse(OnDeviceMapping.unreadSpeech(audio, audio.size))
        // the recognizer stopped in the pause: the second burst of speech was never written
        assertTrue(OnDeviceMapping.unreadSpeech(audio, loud.size + 100))
        // it stopped after the last word: only silence is left
        assertFalse(OnDeviceMapping.unreadSpeech(loud + quiet, loud.size))
        assertFalse(OnDeviceMapping.unreadSpeech(ShortArray(0), 0))
    }

    // --- pauses ---------------------------------------------------------------------------------------------

    private fun speech(samples: Int) = ShortArray(samples) { if (it % 2 == 0) 3_000 else -3_000 }

    @Test
    fun `a long pause between words is shortened so the recognizer does not end the session there`() {
        // Google's on-device recognizer ignored EXTRA_SEGMENTED_SESSION on an Android 15 emulator and stopped at a
        // 460 ms pause, returning only the first phrase. 200 ms pauses keep it listening to the end.
        val a = speech(4_800)
        val b = speech(4_800)
        val out = OnDeviceMapping.compactPauses(a + ShortArray(16_000) + b)
        assertEquals(4_800 + 3_200 + 4_800, out.size)
        assertTrue(out.copyOfRange(0, 4_800).contentEquals(a))
        assertTrue(out.copyOfRange(8_000, 12_800).contentEquals(b))
    }

    @Test
    fun `short pauses and the words themselves are left alone`() {
        val audio = speech(4_800) + ShortArray(2_240) + speech(4_800)
        assertTrue(OnDeviceMapping.compactPauses(audio).contentEquals(audio))
    }

    @Test
    fun `silence before and after the speech is cut to a short margin`() {
        val words = speech(4_800)
        val out = OnDeviceMapping.compactPauses(ShortArray(16_000) + words + ShortArray(16_000))
        assertEquals(4_800 + 4_800 + 4_800, out.size)
        assertTrue(out.copyOfRange(4_800, 9_600).contentEquals(words))
    }

    @Test
    fun `a recording with no speech is passed through unchanged`() {
        val silence = ShortArray(16_000)
        assertTrue(OnDeviceMapping.compactPauses(silence) === silence)
        val empty = ShortArray(0)
        assertTrue(OnDeviceMapping.compactPauses(empty) === empty)
    }

    // --- results and hints ---------------------------------------------------------------------------------

    @Test
    fun `best text is the first non blank hypothesis`() {
        assertEquals("hello world", OnDeviceMapping.bestText(listOf("  hello world ", "hallo")))
        assertEquals("second", OnDeviceMapping.bestText(listOf("", "  ", "second")))
        assertEquals("", OnDeviceMapping.bestText(emptyList()))
        assertEquals("", OnDeviceMapping.bestText(null))
    }

    @Test
    fun `biasing strings are trimmed, unique and bounded`() {
        assertEquals(listOf("Kubernetes", "OpenTalk"), OnDeviceMapping.biasingStrings(listOf(" Kubernetes ", "", "OpenTalk", "Kubernetes")))
        assertEquals(100, OnDeviceMapping.biasingStrings(List(500) { "w$it" }).size)
        assertEquals(emptyList<String>(), OnDeviceMapping.biasingStrings(listOf("x".repeat(200))))
        assertEquals(2, OnDeviceMapping.biasingStrings(listOf("a", "b", "c"), max = 2).size)
    }
}
