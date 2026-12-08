package com.opentalk.android.engine

import com.opentalk.android.api.CaptureFailure
import com.opentalk.android.model.CopyReason
import com.opentalk.android.model.LlmError
import com.opentalk.android.model.MicEnsureResult
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import com.opentalk.android.model.Toast
import com.opentalk.android.model.ToastAction
import com.opentalk.android.model.ToastKind
import com.opentalk.android.util.Routes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToastCatalogTest {
    private fun stt(code: SttErrorCode) = SttException(code, "message for $code")

    private fun assertError(t: Toast, title: String, canRetry: Boolean = false, action: ToastAction? = null) {
        assertEquals(title, t.title)
        assertEquals(ToastKind.Error(canRetry), t.kind)
        assertEquals(action, t.action)
        assertEquals(4000L, t.holdMs)
        assertEquals("the controller assigns ids", 0L, t.id)
    }

    @Test
    fun `constants are the exact strings`() {
        assertEquals("Copied", ToastCatalog.COPIED)
        assertEquals("We didn't catch that", ToastCatalog.NO_SPEECH)
        assertEquals("Microphone unavailable", ToastCatalog.MIC_UNAVAILABLE)
        assertEquals("Something went wrong", ToastCatalog.GENERIC)
        assertEquals("Couldn't paste", ToastCatalog.CANT_PASTE)
        assertEquals("Recording limit reached", ToastCatalog.LIMIT)
        assertEquals("Nothing to rewrite", ToastCatalog.NOTHING_TO_REWRITE)
        assertEquals("Open OpenTalk to enable the microphone", ToastCatalog.OPEN_APP_FOR_MIC)
        assertEquals("Copied: turn on typing to insert", ToastCatalog.ENABLE_ACCESSIBILITY)
        assertEquals("Allow microphone access", ToastCatalog.MIC_PERMISSION)
    }

    @Test
    fun `copied is a 1600 ms copied toast`() {
        val t = ToastCatalog.copied()
        assertEquals("Copied", t.title)
        assertEquals(ToastKind.Copied, t.kind)
        assertEquals(1600L, t.holdMs)
        assertNull(t.action)
    }

    @Test
    fun `stt failure titles follow the desktop table`() {
        val expected = mapOf(
            SttErrorCode.AUTH_FAILED to "Check your API key",
            SttErrorCode.QUOTA_EXHAUSTED to "Out of credits",
            SttErrorCode.RATE_LIMITED to "Rate limited",
            SttErrorCode.ACCESS_DENIED to "Access denied",
            SttErrorCode.MODEL_NOT_FOUND to "Model not found",
            SttErrorCode.PAYLOAD_TOO_LARGE to "Recording too long",
            SttErrorCode.TIMEOUT to "Connection problem",
            SttErrorCode.UNAVAILABLE to "Connection problem",
            SttErrorCode.UNREACHABLE to "Connection problem",
            SttErrorCode.NOT_CONFIGURED to "Set up speech-to-text",
            SttErrorCode.BAD_REQUEST to "Transcription failed",
            SttErrorCode.NO_SPEECH to "Transcription failed",
            SttErrorCode.STREAMING_ONLY to "Transcription failed",
            SttErrorCode.CANCELLED to "Transcription failed",
            SttErrorCode.OTHER to "Transcription failed",
        )
        assertEquals("every code is covered", SttErrorCode.entries.toSet(), expected.keys)
        for ((code, title) in expected) {
            assertEquals(code.toString(), title, ToastCatalog.sttFailure(stt(code), "OpenAI", canRetry = true).title)
        }
    }

    @Test
    fun `not configured and auth failed open the stt route without a retry arrow`() {
        for (code in listOf(SttErrorCode.NOT_CONFIGURED, SttErrorCode.AUTH_FAILED)) {
            val t = ToastCatalog.sttFailure(stt(code), "OpenAI", canRetry = true)
            assertEquals(ToastKind.Error(false), t.kind)
            assertEquals(ToastAction.OpenRoute(Routes.STT), t.action)
        }
    }

    @Test
    fun `other stt failures retry when audio was kept and just dismiss otherwise`() {
        val retry = ToastCatalog.sttFailure(stt(SttErrorCode.TIMEOUT), "OpenAI", canRetry = true)
        assertEquals(ToastKind.Error(true), retry.kind)
        assertEquals(ToastAction.Retry, retry.action)
        val noRetry = ToastCatalog.sttFailure(stt(SttErrorCode.TIMEOUT), "OpenAI", canRetry = false)
        assertEquals(ToastKind.Error(false), noRetry.kind)
        assertNull(noRetry.action)
    }

    @Test
    fun `preflight asks for the provider key or for setup and opens the stt route`() {
        val e = stt(SttErrorCode.NOT_CONFIGURED)
        assertError(ToastCatalog.preflightFailure(e, "Groq"), "Add your Groq key", action = ToastAction.OpenRoute(Routes.STT))
        assertEquals("Open Settings > Speech-to-Text to add it.", ToastCatalog.preflightFailure(e, "Groq").detail)
        assertError(ToastCatalog.preflightFailure(e, "Your server"), "Set up speech-to-text", action = ToastAction.OpenRoute(Routes.STT))
        assertError(ToastCatalog.preflightFailure(e, ""), "Set up speech-to-text", action = ToastAction.OpenRoute(Routes.STT))
    }

    @Test
    fun `rewrite fallbacks use the rewrite card titles`() {
        val cleanup = ToastAction.OpenRoute(Routes.CLEANUP)
        assertError(ToastCatalog.rewriteFallback(LlmError.NotConfigured), "Add an AI key to rewrite", action = cleanup)
        assertError(ToastCatalog.rewriteFallback(LlmError.Timeout), "Rewrite timed out")
        assertError(ToastCatalog.rewriteFallback(LlmError.Http(401, "x")), "Check your AI key", action = cleanup)
        assertError(ToastCatalog.rewriteFallback(LlmError.Http(403, "x")), "Check your AI key", action = cleanup)
        assertError(ToastCatalog.rewriteFallback(LlmError.Http(429, "x")), "AI provider rate limited")
        assertError(ToastCatalog.rewriteFallback(LlmError.Http(500, "x")), "AI provider unreachable")
        assertError(ToastCatalog.rewriteFallback(LlmError.Network("x")), "AI provider unreachable")
        assertError(ToastCatalog.rewriteFallback(LlmError.InvalidOutput("x")), "Rewrite didn't look right")
    }

    @Test
    fun `capture failures`() {
        for (f in listOf(CaptureFailure.START_FAILED, CaptureFailure.TIMEOUT, CaptureFailure.SILENCED)) {
            val t = ToastCatalog.captureFailure(f)
            assertError(t, "Microphone unavailable")
            assertNotNull(f.toString(), t.detail)
        }
        assertError(
            ToastCatalog.captureFailure(CaptureFailure.NO_PERMISSION),
            "Allow microphone access",
            action = ToastAction.OpenRoute(Routes.ONBOARDING),
        )
    }

    @Test
    fun `mic ensure results`() {
        assertNull(ToastCatalog.micEnsure(MicEnsureResult.READY))
        assertError(
            ToastCatalog.micEnsure(MicEnsureResult.NEEDS_APP_OPEN)!!,
            "Open OpenTalk to enable the microphone",
            action = ToastAction.OpenRoute(Routes.HOME),
        )
        assertError(
            ToastCatalog.micEnsure(MicEnsureResult.NO_PERMISSION)!!,
            "Allow microphone access",
            action = ToastAction.OpenRoute(Routes.ONBOARDING),
        )
    }

    @Test
    fun `paste problems`() {
        assertNull(ToastCatalog.pasteProblem(CopyReason.NO_TEXT_FIELD))
        assertNull(ToastCatalog.pasteProblem(CopyReason.INSERT_UNVERIFIED))
        assertNull(ToastCatalog.pasteProblem(CopyReason.AUTO_PASTE_OFF))
        assertError(
            ToastCatalog.pasteProblem(CopyReason.SERVICE_DISABLED)!!,
            "Copied: turn on typing to insert",
            action = ToastAction.OpenRoute(Routes.ONBOARDING),
        )
        assertError(ToastCatalog.pasteProblem(CopyReason.SENSITIVE_FIELD)!!, "Couldn't paste")
        assertError(ToastCatalog.pasteProblem(CopyReason.INSERT_FAILED)!!, "Couldn't paste")
    }

    @Test
    fun `plain notices`() {
        assertError(ToastCatalog.noSpeech(), "We didn't catch that")
        assertError(ToastCatalog.nothingToRewrite(), "Nothing to rewrite")
        assertError(ToastCatalog.recordingLimit(), "Recording limit reached")
        assertError(ToastCatalog.generic(), "Something went wrong")
    }

    @Test
    fun `details never repeat dictated text and are short`() {
        val all = listOf(
            ToastCatalog.nothingToRewrite(), ToastCatalog.recordingLimit(),
            ToastCatalog.captureFailure(CaptureFailure.SILENCED), ToastCatalog.rewriteFallback(LlmError.Timeout),
        )
        assertTrue(all.all { (it.detail ?: "").length < 120 })
    }
}
