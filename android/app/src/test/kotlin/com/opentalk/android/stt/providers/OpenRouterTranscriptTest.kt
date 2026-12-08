package com.opentalk.android.stt.providers

import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import com.opentalk.android.stt.SttTestSupport
import com.opentalk.android.testing.FakeHttpTransport
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** Port of the `clean_transcript` tests of desktop `openrouter.rs`. */
class OpenRouterTranscriptTest {
    @Test
    fun stripsWrapperTextAndKeepsRealDictation() {
        val table = listOf(
            "Hello there." to "Hello there.",
            "  Hello there.\n" to "Hello there.",
            "```\nHello there.\n```" to "Hello there.",
            "```text\nHello there.\n```" to "Hello there.",
            "```" to "",
            "Here is the transcription:\n\nHello there." to "Hello there.",
            "Here's the transcript:\nHello there." to "Hello there.",
            "Sure, here you go:\nHello there." to "Hello there.",
            "Transcription: Hello there." to "Hello there.",
            "TRANSCRIPT: Hello there." to "Hello there.",
            "\"Hello there.\"" to "Hello there.",
            "“Hello there.”" to "Hello there.",
            "He said \"hi\" and left." to "He said \"hi\" and left.",
            "\"One.\" \"Two.\"" to "\"One.\" \"Two.\"",
            "Here is what happened: we shipped." to "Here is what happened: we shipped.",
            "(No output)" to "",
            "(No audio provided)" to "",
            "[silence]" to "",
            "*inaudible*" to "",
            "<blank>" to "",
            "[background noise and music playing right now ok]" to "[background noise and music playing right now ok]",
            "I’m sorry, but I can’t transcribe the audio." to "",
            "I'm sorry, but I can't transcribe the audio because no audio was provided." to "",
            "Unfortunately there is no audio file attached." to "",
            "I'm sorry I can't make the meeting tomorrow." to "I'm sorry I can't make the meeting tomorrow.",
            "I can't believe we shipped it." to "I can't believe we shipped it.",
            "I can't transcribe the interview until Friday." to "I can't transcribe the interview until Friday.",
            "Sorry, the audio file was corrupted, can you resend it?" to "Sorry, the audio file was corrupted, can you resend it?",
            "I'm unable to process the audio you sent." to "",
            "(laughs) that was great" to "(laughs) that was great",
            "(Please send the report) ok" to "(Please send the report) ok",
            "" to "",
        )
        for ((raw, want) in table) assertEquals(raw, want, OpenRouterTranscript.clean(raw))
    }

    @Test
    fun aLongRefusalLikeTextIsKept() {
        val long = "I'm sorry, but I can't transcribe the audio. " + "x".repeat(300)
        assertEquals(long, OpenRouterTranscript.clean(long))
    }

    @Test
    fun placeholdersAreBracketedShortAndKeywordBearing() {
        assertEquals(true, OpenRouterTranscript.isPlaceholder("(no speech)"))
        assertEquals(true, OpenRouterTranscript.isPlaceholder("[ Music ]"))
        assertEquals(false, OpenRouterTranscript.isPlaceholder("(hello)"))
        assertEquals(false, OpenRouterTranscript.isPlaceholder("()"))
        assertEquals(false, OpenRouterTranscript.isPlaceholder("(a) (no speech)"))
        assertEquals(false, OpenRouterTranscript.isPlaceholder("no speech"))
    }

    @Test
    fun providerErrorsOnTheOpenRouterRoute() {
        val c = OtConfig()
        fun fail(status: Int, body: String, model: String = "m", key: String? = "sk-or-v1-test-key-0001"): SttException {
            val http = FakeHttpTransport().enqueue(FakeHttpTransport.json(status, body))
            return try {
                runBlocking { OpenRouterProvider(http).transcribe(SttTestSupport.wav, SttTestSupport.opts(model), SttTestSupport.creds(key), c) }
                throw AssertionError("expected failure")
            } catch (e: SttException) {
                e
            }
        }
        val auth = fail(401, """{"error":{"message":"No auth credentials found","code":401}}""")
        assertEquals(SttErrorCode.AUTH_FAILED, auth.code)
        assertEquals("OpenRouter rejected your API key.", auth.userMessage)
        assertEquals(SttErrorCode.QUOTA_EXHAUSTED, fail(402, "{}").code)
        val nf = fail(404, """{"error":{"message":"No endpoints found for x/y"}}""", model = "x/y")
        assertEquals(SttErrorCode.MODEL_NOT_FOUND, nf.code)
        assertEquals("OpenRouter doesn't recognize the model “x/y”.", nf.userMessage)
        assertEquals(SttErrorCode.NOT_CONFIGURED, fail(200, "{}", key = null).code)
    }
}
