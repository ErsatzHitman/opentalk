package com.opentalk.android.text

import com.opentalk.android.api.CoreException
import com.opentalk.android.model.AiCleanupConfig
import com.opentalk.android.model.LlmError
import com.opentalk.android.model.LlmException
import com.opentalk.android.model.LlmTask
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.RewriteDetection
import com.opentalk.android.model.RewriteState
import com.opentalk.android.model.Snippet
import com.opentalk.android.model.ValidationResult
import com.opentalk.android.testing.FakeClock
import com.opentalk.android.testing.FakeLlmClient
import com.opentalk.android.testing.FakeLog
import com.opentalk.android.testing.FakeTextCore
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DefaultTextPipelineTest {
    private val log = FakeLog()
    private val core = FakeTextCore()
    private val llm = FakeLlmClient()
    private val clock = FakeClock()
    private val pipeline = DefaultTextPipeline(core, llm, clock)

    @Before fun setUp() { log.install() }

    @After fun tearDown() { log.uninstall() }

    private fun cfg(
        ai: Boolean = false,
        rewrite: Boolean = true,
        trigger: String = "rewrite this concisely",
        language: String = "auto",
        snippets: List<Snippet> = emptyList(),
        dictionary: List<String> = listOf("OpenTalk"),
        customPrompt: String = "",
    ) = OtConfig(
        language = language,
        aiCleanup = AiCleanupConfig(enabled = ai, rewriteEnabled = rewrite, customPrompt = customPrompt),
        rewriteTrigger = trigger,
        snippets = snippets,
        dictionary = dictionary,
    )

    private fun match(body: String, instructions: String? = null) =
        RewriteDetection(RewriteDetection.Kind.MATCH, body, instructions, null)

    private val onlyPhrase = RewriteDetection(RewriteDetection.Kind.ONLY_PHRASE, "", null, null)
    private val wordy = "so I was thinking that maybe we could move the meeting to friday afternoon"

    // ---- NO_MATCH -------------------------------------------------------------------------------------------------------------

    @Test
    fun noMatchWithAiOffPassesTheDeterministicTextAndMakesNoLlmCall() = runTest {
        core.cleanupResult = { _, _, _, _ -> "Hello there." }
        val r = pipeline.clean("um hello there", "en", 900, cfg(ai = false))
        assertEquals("um hello there", r.raw)
        assertEquals("Hello there.", r.text)
        assertFalse(r.aiCleaned)
        assertNull(r.cleanupError)
        assertEquals(RewriteState.None, r.rewrite)
        assertNull(r.original)
        assertTrue(llm.calls.isEmpty())
    }

    @Test
    fun noMatchWithAiOkReplacesTheText() = runTest {
        core.cleanupResult = { _, _, _, _ -> "hello there" }
        llm.reply = { _, _, _ -> "  Hello there!  " }
        val r = pipeline.clean("hello there", "en", 900, cfg(ai = true, customPrompt = "CUSTOM"))
        assertEquals("Hello there!", r.text)
        assertTrue(r.aiCleaned)
        assertNull(r.cleanupError)
        val (task, system, user) = llm.calls.single()
        assertEquals(LlmTask.CLEANUP, task)
        assertEquals("CUSTOM", system)
        assertEquals("cleanup: hello there", user)
    }

    @Test
    fun cleanupUsesTheValidatedAndSanitizedText() = runTest {
        core.cleanupResult = { _, _, _, _ -> "hello there" }
        llm.reply = { _, _, _ -> "Here is the cleaned transcript:\nHello there." }
        core.validateResult = { task, input, output ->
            assertEquals(LlmTask.CLEANUP, task)
            assertEquals("hello there", input)
            assertTrue(output.startsWith("Here is"))
            ValidationResult(true, "Hello there.", null)
        }
        assertEquals("Hello there.", pipeline.clean("hello there", null, 900, cfg(ai = true)).text)
    }

    @Test
    fun noMatchWithAiErrorKeepsTheDeterministicTextAndRecordsTheError() = runTest {
        core.cleanupResult = { _, _, _, _ -> "Hello there." }
        llm.failure = LlmException(LlmError.Timeout)
        val r = pipeline.clean("hello there", null, 900, cfg(ai = true))
        assertEquals("Hello there.", r.text)
        assertFalse(r.aiCleaned)
        assertEquals(LlmError.Timeout, r.cleanupError)
        assertEquals(RewriteState.None, r.rewrite)
    }

    @Test
    fun noMatchWithAiEmptyReplyKeepsTheTextAndSaysTheModelReturnedNothing() = runTest {
        core.cleanupResult = { _, _, _, _ -> "ok thanks" }
        llm.reply = { _, _, _ -> "   " }
        val r = pipeline.clean("ok thanks", null, 900, cfg(ai = true))
        assertEquals("ok thanks", r.text)
        assertFalse(r.aiCleaned)
        assertEquals(LlmError.InvalidOutput("the model returned nothing"), r.cleanupError)
        // a valid-but-empty validated text counts the same
        core.validateResult = { _, _, _ -> ValidationResult(true, "", null) }
        llm.reply = { _, _, _ -> "something" }
        assertEquals(LlmError.InvalidOutput("the model returned nothing"), pipeline.clean("ok thanks", null, 900, cfg(ai = true)).cleanupError)
    }

    @Test
    fun noMatchWithAiInvalidReplyKeepsTheTextAndCarriesTheValidatorsReason() = runTest {
        core.cleanupResult = { _, _, _, _ -> "Hello there." }
        llm.reply = { _, _, _ -> "Hello there. Hello there." }
        core.validateResult = { _, _, _ -> ValidationResult(false, null, "output duplicates the input") }
        val r = pipeline.clean("hello there", null, 900, cfg(ai = true))
        assertEquals("Hello there.", r.text)
        assertFalse(r.aiCleaned)
        assertEquals(LlmError.InvalidOutput("output duplicates the input"), r.cleanupError)
    }

    @Test
    fun anInvalidVerdictWithoutAMessageStillFails() = runTest {
        core.validateResult = { _, _, _ -> ValidationResult(false, null, null) }
        val r = pipeline.clean("hello there", null, 900, cfg(ai = true))
        assertTrue(r.cleanupError is LlmError.InvalidOutput)
        assertEquals("hello there", r.text)
    }

    @Test
    fun aClientThatBreaksItsContractDoesNotCrashTheDictation() = runTest {
        val broken = object : com.opentalk.android.api.LlmClient {
            override suspend fun complete(task: LlmTask, cfg: OtConfig, system: String, user: String): String = error("boom with secret text")
        }
        val r = DefaultTextPipeline(core, broken, clock).clean("hello there", null, 900, cfg(ai = true))
        assertEquals("hello there", r.text)
        assertEquals(LlmError.Network("unexpected IllegalStateException"), r.cleanupError)
        assertFalse(log.messages().any { "secret text" in it })
    }

    // ---- ONLY_PHRASE and the rewrite branch ----------------------------------------------------------------------------------------

    @Test
    fun onlyPhraseIsNothingToRewriteWithEmptyText() = runTest {
        core.cleanupResult = { _, _, _, _ -> "rewrite this concisely" }
        core.detectResult = { _, _, _ -> onlyPhrase }
        val r = pipeline.clean("rewrite this concisely", null, 900, cfg(ai = true, snippets = listOf(Snippet("a", "b"))))
        assertEquals("", r.text)
        assertEquals(RewriteState.NothingToRewrite, r.rewrite)
        assertTrue(llm.calls.isEmpty())
        assertFalse("snippets are not expanded on empty text", "expandSnippets" in core.calls)
    }

    @Test
    fun shortBodyWithoutInstructionsIsPastedAsSpokenWithoutACall() = runTest {
        core.cleanupResult = { _, _, _, _ -> "send it now rewrite this concisely" }
        core.detectResult = { _, _, _ -> match("send it now") }
        val r = pipeline.clean("x", null, 900, cfg(ai = true))
        assertEquals("send it now", r.text)
        assertEquals(RewriteState.Skipped, r.rewrite)
        assertNull(r.original)
        assertEquals(0, r.rewriteMs)
        assertTrue(llm.calls.isEmpty())
    }

    @Test
    fun aFourWordBodyIsRewritten() = runTest {
        core.detectResult = { _, _, _ -> match("send it right now") }
        llm.reply = { _, _, _ -> "Send it now." }
        val r = pipeline.clean("x", null, 900, cfg())
        assertEquals(RewriteState.Done, r.rewrite)
        assertEquals("Send it now.", r.text)
        assertEquals("send it right now", r.original)
    }

    @Test
    fun rewriteDoneReplacesTheTextAndKeepsTheOriginalBody() = runTest {
        core.cleanupResult = { _, _, _, _ -> "$wordy rewrite this concisely" }
        core.detectResult = { _, _, _ -> match(wordy) }
        llm.reply = { _, _, _ -> "Move the meeting to Friday afternoon." }
        // the rewrite works with AI cleanup OFF
        val r = pipeline.clean("raw", "en", 2_000, cfg(ai = false))
        assertEquals("Move the meeting to Friday afternoon.", r.text)
        assertEquals(RewriteState.Done, r.rewrite)
        assertEquals(wordy, r.original)
        assertFalse(r.aiCleaned)
        val (task, system, user) = llm.calls.single()
        assertEquals(LlmTask.REWRITE, task)
        assertEquals("REWRITE SYSTEM PROMPT", system)
        assertEquals("rewrite: $wordy", user)
    }

    @Test
    fun rewriteTimingComesFromTheClock() = runTest {
        core.detectResult = { _, _, _ -> match(wordy) }
        llm.reply = { _, _, _ -> clock.advance(1_500); "Short." }
        val r = pipeline.clean("raw", null, 900, cfg())
        assertEquals(1_500, r.rewriteMs)
        assertEquals(1_500, r.cleanupMs)
    }

    @Test
    fun rewriteFailedFallsBackToTheDeterministicBodyNotCleanup() = runTest {
        core.cleanupResult = { _, _, _, _ -> "$wordy rewrite this concisely" }
        core.detectResult = { _, _, _ -> match(wordy) }
        llm.failure = LlmException(LlmError.Http(401, "bad key"))
        // AI cleanup is ON, yet no cleanup call follows a failed rewrite
        val r = pipeline.clean("raw", null, 900, cfg(ai = true))
        assertEquals(wordy, r.text)
        assertEquals(RewriteState.Failed(LlmError.Http(401, "bad key")), r.rewrite)
        assertNull(r.original)
        assertFalse(r.aiCleaned)
        assertNull(r.cleanupError)
        assertEquals(1, llm.calls.size)
        assertEquals(LlmTask.REWRITE, llm.calls.single().first)
    }

    @Test
    fun rewriteInvalidAndEmptyOutputsFailWithTheBodyFallback() = runTest {
        core.detectResult = { _, _, _ -> match(wordy) }
        llm.reply = { _, _, _ -> "garbage" }
        core.validateResult = { task, _, _ ->
            assertEquals(LlmTask.REWRITE, task)
            ValidationResult(false, null, "rewrite is longer than the input")
        }
        val bad = pipeline.clean("raw", null, 900, cfg())
        assertEquals(wordy, bad.text)
        assertEquals(RewriteState.Failed(LlmError.InvalidOutput("rewrite is longer than the input")), bad.rewrite)

        core.validateResult = { _, _, o -> ValidationResult(true, o, null) }
        llm.reply = { _, _, _ -> "  " }
        val empty = pipeline.clean("raw", null, 900, cfg())
        assertEquals(wordy, empty.text)
        assertEquals(RewriteState.Failed(LlmError.InvalidOutput("empty rewrite")), empty.rewrite)
    }

    @Test
    fun notConfiguredRewriteFailsWithTheBody() = runTest {
        core.detectResult = { _, _, _ -> match(wordy) }
        llm.failure = LlmException(LlmError.NotConfigured)
        val r = pipeline.clean("raw", null, 900, cfg())
        assertEquals(RewriteState.Failed(LlmError.NotConfigured), r.rewrite)
        assertEquals(wordy, r.text)
    }

    @Test
    fun guidedRewriteUsesTheGuidedTaskAndSkipsTheWordMinimum() = runTest {
        core.detectResult = { _, _, _ -> match("tell bob hi", instructions = "  make it formal ") }
        llm.reply = { _, _, _ -> "Please tell Bob I said hello." }
        core.validateResult = { task, _, o ->
            assertEquals(LlmTask.GUIDED_REWRITE, task)
            ValidationResult(true, o, null)
        }
        val r = pipeline.clean("raw", null, 900, cfg())
        assertEquals("Please tell Bob I said hello.", r.text)
        assertEquals(RewriteState.Done, r.rewrite)
        assertEquals("tell bob hi", r.original)
        val (task, system, user) = llm.calls.single()
        assertEquals(LlmTask.GUIDED_REWRITE, task)
        assertEquals("REWRITE SYSTEM PROMPT + make it formal", system)
        assertEquals("guided: tell bob hi", user)
        assertFalse("rewriteWordCount" in core.calls)
    }

    @Test
    fun blankInstructionsCountAsNone() = runTest {
        core.detectResult = { _, _, _ -> match("tell bob hi", instructions = "   ") }
        val r = pipeline.clean("raw", null, 900, cfg())
        assertEquals(RewriteState.Skipped, r.rewrite)
        assertTrue(llm.calls.isEmpty())
    }

    @Test
    fun rewriteHintsAreDictionaryWordsAndSnippetTriggers() = runTest {
        core.detectResult = { _, _, _ -> match(wordy) }
        pipeline.clean("raw", null, 900, cfg(snippets = listOf(Snippet("my email", "me@x.com"))))
        assertTrue("hintWords" in core.calls)
        // cleanup hints are the dictionary only: no hintWords call on the cleanup path
        core.calls.clear()
        core.detectResult = { c, _, _ -> RewriteDetection(RewriteDetection.Kind.NO_MATCH, c, null, null) }
        pipeline.clean("raw", null, 900, cfg(ai = true, snippets = listOf(Snippet("my email", "me@x.com"))))
        assertFalse("hintWords" in core.calls)
    }

    // ---- snippets, language, ordering --------------------------------------------------------------------------------------------

    @Test
    fun snippetsAreExpandedLastOnTheFinalText() = runTest {
        val order = mutableListOf<String>()
        core.cleanupResult = { _, _, _, _ -> order += "cleanup"; "my email please" }
        llm.reply = { _, _, _ -> order += "llm"; "My email, please." }
        val snippetCore = object {
            val seen = mutableListOf<String>()
        }
        val c = object : com.opentalk.android.api.TextCore by core {
            override fun expandSnippets(text: String, snippets: List<Snippet>): String {
                order += "snippets"
                snippetCore.seen += text
                return text.replace("My email", "me@example.com")
            }
        }
        val r = DefaultTextPipeline(c, llm, clock).clean("raw", null, 900, cfg(ai = true, snippets = listOf(Snippet("my email", "me@example.com"))))
        assertEquals("me@example.com, please.", r.text)
        assertEquals(listOf("cleanup", "llm", "snippets"), order)
        assertEquals(listOf("My email, please."), snippetCore.seen)
    }

    @Test
    fun snippetsAreExpandedOnTheRewriteResultToo() = runTest {
        val c = object : com.opentalk.android.api.TextCore by core {
            override fun expandSnippets(text: String, snippets: List<Snippet>) = text.replace("sig", "Best, Alex")
        }
        core.detectResult = { _, _, _ -> match(wordy) }
        llm.reply = { _, _, _ -> "Move it to Friday. sig" }
        val r = DefaultTextPipeline(c, llm, clock).clean("raw", null, 900, cfg())
        assertEquals("Move it to Friday. Best, Alex", r.text)
        assertEquals(wordy, r.original)
    }

    @Test
    fun languageIsTheDetectedOneOnlyWhenAuto() = runTest {
        val langs = mutableListOf<String?>()
        core.detectResult = { c, _, lang -> langs += lang; RewriteDetection(RewriteDetection.Kind.NO_MATCH, c, null, null) }
        pipeline.clean("a", "fr", 900, cfg(language = "auto"))
        pipeline.clean("a", "fr", 900, cfg(language = "de"))
        pipeline.clean("a", null, 900, cfg(language = "auto"))
        pipeline.clean("a", "fr", 900, cfg(language = " AUTO "))
        assertEquals(listOf("fr", "de", null, "fr"), langs)
    }

    @Test
    fun theSystemPromptAlwaysGetsTheConfiguredLanguage() = runTest {
        val langs = mutableListOf<String?>()
        val c = object : com.opentalk.android.api.TextCore by core {
            override fun cleanupSystemPrompt(customPrompt: String, lang: String?, hints: List<String>): String {
                langs += lang
                return "SYSTEM"
            }
        }
        core.cleanupResult = { _, _, _, _ -> "hello there" }
        val p = DefaultTextPipeline(c, llm, clock)
        p.clean("a", null, 900, cfg(ai = true, language = "auto"))
        p.clean("a", "fr", 900, cfg(ai = true, language = "auto"))
        p.clean("a", "fr", 900, cfg(ai = true, language = "de"))
        assertEquals(listOf<String?>("auto", "auto", "de"), langs)
    }

    @Test
    fun theDetectedLanguageAndSpeechMsReachTheDeterministicCleanup() = runTest {
        var seen: Pair<String?, Long?>? = null
        core.cleanupResult = { t, _, lang, ms -> seen = lang to ms; t }
        pipeline.clean("a", "es", 1_234, cfg(language = "de"))
        assertEquals("es" to 1_234L, seen)
    }

    // ---- empty deterministic text, trigger off -----------------------------------------------------------------------------------------

    @Test
    fun emptyDeterministicTextCallsNeitherDetectRewriteNorTheLlm() = runTest {
        core.cleanupResult = { _, _, _, _ -> "" }
        val r = pipeline.clean("um uh", "en", 900, cfg(ai = true))
        assertEquals("", r.text)
        assertEquals("um uh", r.raw)
        assertFalse(r.aiCleaned)
        assertNull(r.cleanupError)
        assertEquals(RewriteState.None, r.rewrite)
        assertFalse("detectRewrite" in core.calls)
        assertTrue(llm.calls.isEmpty())
        assertFalse("expandSnippets" in core.calls)
    }

    @Test
    fun aDisabledOrBlankTriggerSkipsDetection() = runTest {
        pipeline.clean("hello", null, 900, cfg(rewrite = false))
        pipeline.clean("hello", null, 900, cfg(trigger = "   "))
        assertFalse("detectRewrite" in core.calls)
        pipeline.clean("hello", null, 900, cfg())
        assertTrue("detectRewrite" in core.calls)
    }

    @Test
    fun anUnusablePhraseIsLoggedWithoutItsText() = runTest {
        core.detectResult = { c, _, _ -> RewriteDetection(RewriteDetection.Kind.NO_MATCH, c, null, "needs two words") }
        val r = pipeline.clean("hello world", null, 900, cfg(trigger = "secret phrase here"))
        assertEquals("hello world", r.text)
        assertFalse(log.messages().any { "secret phrase here" in it || "hello world" in it })
        assertTrue(log.messages(5).isNotEmpty())
    }

    // ---- core failures -----------------------------------------------------------------------------------------------------------

    @Test
    fun aCoreExceptionDegradesToTheRawText() = runTest {
        core.failWith = CoreException("bridge down with hello")
        val r = pipeline.clean("hello there", "en", 900, cfg(ai = true))
        assertEquals("hello there", r.text)
        assertEquals("hello there", r.raw)
        assertFalse(r.aiCleaned)
        assertNull(r.cleanupError)
        assertEquals(RewriteState.None, r.rewrite)
        assertNull(r.original)
        assertTrue(llm.calls.isEmpty())
        assertFalse(log.messages().any { "hello" in it })
    }

    @Test
    fun anUnavailableCoreReturnsTheRawTextWithoutCallingIt() = runTest {
        core.available = false
        val r = pipeline.clean("hello there", "en", 900, cfg(ai = true))
        assertEquals("hello there", r.text)
        assertTrue(core.calls.isEmpty())
        assertTrue(llm.calls.isEmpty())
    }

    @Test
    fun aCoreExceptionMidWayStillPastesTheRawText() = runTest {
        // deterministic cleanup worked and the LLM answered, then the validator's bridge call blows up
        core.cleanupResult = { _, _, _, _ -> "Hello there." }
        llm.reply = { _, _, _ -> "Hello there!" }
        core.validateResult = { _, _, _ -> throw CoreException("validate failed") }
        val r = pipeline.clean("um hello there", "en", 900, cfg(ai = true))
        assertEquals("um hello there", r.text)
        assertFalse(r.aiCleaned)
        assertEquals(1, llm.calls.size)
    }

    @Test
    fun aCoreExceptionInTheRewriteBranchDegradesToRaw() = runTest {
        core.detectResult = { _, _, _ -> throw CoreException("detect failed") }
        val r = pipeline.clean("um hello there friend", null, 900, cfg())
        assertEquals("um hello there friend", r.text)
        assertEquals(RewriteState.None, r.rewrite)
    }

    @Test
    fun cancellationIsNotSwallowed() = runTest {
        val cancelling = object : com.opentalk.android.api.LlmClient {
            override suspend fun complete(task: LlmTask, cfg: OtConfig, system: String, user: String): String =
                throw kotlinx.coroutines.CancellationException("cancelled")
        }
        try {
            DefaultTextPipeline(core, cancelling, clock).clean("hello there", null, 900, cfg(ai = true))
            throw AssertionError("expected a CancellationException")
        } catch (e: kotlinx.coroutines.CancellationException) {
            assertEquals("cancelled", e.message)
        }
    }

    @Test
    fun cleanupMsCoversTheWholePipeline() = runTest {
        core.cleanupResult = { _, _, _, _ -> clock.advance(40); "hello there" }
        llm.reply = { _, _, _ -> clock.advance(700); "Hello there." }
        val r = pipeline.clean("hello there", null, 900, cfg(ai = true))
        assertEquals(740, r.cleanupMs)
        assertEquals(0, r.rewriteMs)
    }
}
