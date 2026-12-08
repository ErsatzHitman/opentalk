package com.opentalk.android.stt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SttPromptTest {
    @Test
    fun baseLangSplitsAndLowercases() {
        assertEquals("en", SttPrompt.baseLang("en-US"))
        assertEquals("zh", SttPrompt.baseLang("zh_CN"))
        assertEquals("pt", SttPrompt.baseLang(" PT-br "))
        assertEquals("de", SttPrompt.baseLang("de"))
    }

    @Test
    fun languageOrNullTreatsBlankAndAutoAsNull() {
        assertNull(SttPrompt.languageOrNull(null))
        assertNull(SttPrompt.languageOrNull(""))
        assertNull(SttPrompt.languageOrNull("  "))
        assertNull(SttPrompt.languageOrNull("auto"))
        assertNull(SttPrompt.languageOrNull("AUTO"))
        assertEquals("en-US", SttPrompt.languageOrNull(" en-US "))
    }

    @Test
    fun splitTermsSplitsOnCommasAndLineBreaksAndDropsAngleBrackets() {
        assertEquals(
            listOf("Priya", "OpenTalk", "a", "b", "c"),
            SttPrompt.splitTerms(listOf(" Priya ", "Open<Talk>", "a,b\r\nc", " , ,")),
        )
        assertEquals(emptyList<String>(), SttPrompt.splitTerms(listOf("", "<>", " , ")))
    }

    @Test
    fun joinPromptUsesCommaSpaceAndTrimsEntries() {
        assertEquals("Priya, OpenTalk", SttPrompt.joinPrompt(listOf(" Priya ", "", "OpenTalk"), 900))
        assertEquals("", SttPrompt.joinPrompt(emptyList(), 900))
    }

    @Test
    fun joinPromptCutsAtTheLastCommaInsideTheBudget() {
        // "alpha, beta, gamma" has 18 chars; budget 14 cuts inside "gamma" -> last comma inside the head is at 11
        assertEquals("alpha, beta", SttPrompt.joinPrompt(listOf("alpha", "beta", "gamma"), 14))
        // exactly at the budget: nothing is cut
        assertEquals("alpha, beta, gamma", SttPrompt.joinPrompt(listOf("alpha", "beta", "gamma"), 18))
        // no comma inside the head: hard cut
        assertEquals("abcde", SttPrompt.joinPrompt(listOf("abcdefghij"), 5))
        // a comma at index 0 does not count
        assertEquals(",ab", SttPrompt.trimPrompt(",abcdef", 3))
    }

    @Test
    fun trimPromptCountsCodePointsNotUtf16Units() {
        val s = "😀😀😀" // three emoji = 6 UTF-16 units
        assertEquals(s, SttPrompt.trimPrompt(s, 3))
        assertEquals("😀😀", SttPrompt.trimPrompt(s, 2))
    }

    @Test
    fun percentEncodeKeepsUnreservedAndEscapesTheRestUppercase() {
        assertEquals("abcXYZ019-_.!~*'()", SttPrompt.percentEncode("abcXYZ019-_.!~*'()"))
        assertEquals("a%20b%26c%3Dd%2Fe", SttPrompt.percentEncode("a b&c=d/e"))
        assertEquals("%C3%A9", SttPrompt.percentEncode("é"))
        assertEquals("%E2%82%AC", SttPrompt.percentEncode("€"))
        assertEquals("%F0%9F%98%80", SttPrompt.percentEncode("😀"))
        assertEquals("whisper-1", SttPrompt.percentEncode("whisper-1"))
        assertEquals("a%25b", SttPrompt.percentEncode("a%b"))
    }

    @Test
    fun promptLimitByEndpointAndModel() {
        assertEquals(890, SttPrompt.promptLimit(true, "anything"))
        assertEquals(890, SttPrompt.promptLimit(true, "gpt-4o-transcribe"))
        assertEquals(8000, SttPrompt.promptLimit(false, "gpt-4o-mini-transcribe"))
        assertEquals(8000, SttPrompt.promptLimit(false, " GPT-4o-transcribe "))
        assertEquals(65_536, SttPrompt.promptLimit(false, "gpt-transcribe"))
        assertEquals(900, SttPrompt.promptLimit(false, "whisper-1"))
        assertEquals(900, SttPrompt.promptLimit(false, ""))
    }

    @Test
    fun keytermsCutTo50CharsAndAtMost100() {
        val long = "x".repeat(80)
        assertEquals(listOf("x".repeat(50)), SttPrompt.keyterms(listOf(long)))
        assertEquals(listOf("a", "b"), SttPrompt.keyterms(listOf(" a ", "", "  ", "b")))
        assertEquals(100, SttPrompt.keyterms((1..150).map { "t$it" }).size)
        assertEquals("t100", SttPrompt.keyterms((1..150).map { "t$it" }).last())
    }
}
