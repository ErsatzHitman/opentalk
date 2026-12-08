package com.opentalk.android.core

import com.opentalk.android.NativeApi
import com.opentalk.android.api.CoreException
import com.opentalk.android.api.DictAddResult
import com.opentalk.android.api.DictBudget
import com.opentalk.android.api.DictImport
import com.opentalk.android.api.DictMerge
import com.opentalk.android.api.LlmModelInfo
import com.opentalk.android.api.LlmProviderInfo
import com.opentalk.android.api.SttModelInfo
import com.opentalk.android.api.SttProviderInfo
import com.opentalk.android.api.TextCore
import com.opentalk.android.model.ANDROID_ONLY_KEYS
import com.opentalk.android.model.LlmTask
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.RewriteDetection
import com.opentalk.android.model.Snippet
import com.opentalk.android.model.ValidationResult
import com.opentalk.android.model.toCoreJson
import com.opentalk.android.testing.FakeNativeApi
import com.opentalk.android.testing.Fixtures
import java.lang.reflect.Proxy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** [RustTextCore] over a [FakeNativeApi]: no test loads the native library. */
class RustTextCoreTest {
    private val api = FakeNativeApi()
    private val core = RustTextCore(api)
    private val cfg = Fixtures.fullyPopulatedConfig()
    private val snippets = listOf(Snippet("my email", "me@example.com"), Snippet("sig", "Best,\nAlex"))

    @Before
    fun setUp() = RustTextCore.resetAvailability()

    @After
    fun tearDown() = RustTextCore.resetAvailability()

    /** One TextCore member: how to call it, the native function it maps to, a good reply and the expected result. */
    private class Case(
        val member: String,
        val native: String,
        val okValue: String,
        val expected: Any?,
        val wrongValue: String,
        val call: (TextCore) -> Any?,
    )

    private val cases: List<Case> by lazy {
        listOf(
            Case("cleanup", "cleanup", "\"Hello world.\"", "Hello world.", "7") { it.cleanup("um hello world", cfg, "en", 1200L) },
            Case(
                "detectRewrite", "detectRewrite",
                """{"kind":"match","body":"send it","instructions":"make it formal","phraseProblem":null}""",
                RewriteDetection(RewriteDetection.Kind.MATCH, "send it", "make it formal", null), "[]",
            ) { it.detectRewrite("send it rewrite this concisely", cfg, "en") },
            Case("checkTriggerPhrase", "checkTriggerPhrase", "\"Use at most 80 characters.\"", "Use at most 80 characters.", "false") {
                it.checkTriggerPhrase("phrase", "standard", "en")
            },
            Case("rewriteWordCount", "rewriteWordCount", "3", 3, "\"three\"") { it.rewriteWordCount("a b c") },
            Case("expandSnippets", "expandSnippets", "\"mail me@example.com now\"", "mail me@example.com now", "null") {
                it.expandSnippets("mail my email now", snippets)
            },
            Case("hintWords", "hintWords", """["Zoe","my email"]""", listOf("Zoe", "my email"), "\"x\"") { it.hintWords(listOf("Zoe"), snippets) },
            Case("buildSttPrompt", "buildSttPrompt", "\"a, b\"", "a, b", "[]") { it.buildSttPrompt(listOf("a", "b"), 900) },
            Case("isPromptEcho", "isPromptEcho", "true", true, "\"true\"") { it.isPromptEcho("a b", "a, b") },
            Case("cleanupSystemPrompt", "cleanupSystemPrompt", "\"SYSTEM\"", "SYSTEM", "{}") { it.cleanupSystemPrompt("custom", "de", listOf("Zoe")) },
            Case("rewriteSystemPrompt", "rewriteSystemPrompt", "\"REWRITE\"", "REWRITE", "1") { it.rewriteSystemPrompt("de", listOf("Zoe"), "be formal") },
            Case("userMessage", "userMessage", "\"<transcript>\"", "<transcript>", "[]") { it.userMessage(LlmTask.GUIDED_REWRITE, "hi") },
            Case(
                "validate", "validate", """{"ok":false,"error":"empty rewrite"}""",
                ValidationResult(false, null, "empty rewrite"), "\"ok\"",
            ) { it.validate(LlmTask.REWRITE, "in", "out") },
            Case("sanitize", "sanitize", "\"Hi\"", "Hi", "0") { it.sanitize("<think>x</think>Hi", "hi") },
            Case(
                "registries", "registries", REGISTRIES_JSON,
                com.opentalk.android.api.Registries(
                    stt = listOf(
                        SttProviderInfo(
                            "openai", "OpenAI", "openai", "https://platform.openai.com/api-keys",
                            listOf(SttModelInfo("whisper-1", "Whisper", "Classic", streaming = false, streamingOnly = false)), "whisper-1",
                        ),
                    ),
                    llm = listOf(
                        LlmProviderInfo(
                            "anthropic", "Anthropic", "https://api.anthropic.com/v1", "anthropic", "https://console.anthropic.com/settings/keys",
                            false, listOf(LlmModelInfo("claude-haiku-4-5", "claude-haiku-4-5")), "claude-haiku-4-5",
                        ),
                    ),
                ),
                "[]",
            ) { it.registries() },
            Case("defaultConfig", "defaultConfigJson", RUST_DEFAULT_CONFIG, OtConfig(version = 3, pauseMedia = false), "\"x\"") { it.defaultConfig() },
            Case("version", "version", "\"0.1.0\"", "0.1.0", "1") { it.version() },
            Case("dictAddWords", "dictAddWords", """{"words":["A","B"],"added":1}""", DictAddResult(listOf("A", "B"), 1), "[]") {
                it.dictAddWords(listOf("A"), "a, B")
            },
            Case("dictFilter", "dictFilter", "[0,2]", listOf(0, 2), "{}") { it.dictFilter(listOf("ab", "x", "cab"), "ab") },
            Case(
                "dictBudget", "dictBudget",
                """{"provider":"Groq","maxChars":890,"maxTerms":null,"unused":false,"warning":"w","fitting":3,"total":5}""",
                DictBudget("Groq", 890, null, false, "w", 3, 5), "[]",
            ) { it.dictBudget(cfg) },
            Case(
                "dictParseImport", "dictParseImport", """{"words":["a"],"snippets":[{"trigger":"t","replacement":"r"}]}""",
                DictImport(listOf("a"), listOf(Snippet("t", "r"))), "\"x\"",
            ) { it.dictParseImport("a") },
            Case("dictExportWords", "dictExportWords", "\"{}\"", "{}", "[]") { it.dictExportWords(listOf("a")) },
            Case("dictExportSnippets", "dictExportSnippets", "\"{\\\"snippets\\\":[]}\"", "{\"snippets\":[]}", "5") { it.dictExportSnippets(snippets) },
            Case(
                "dictMergeSnippets", "dictMergeSnippets", """{"snippets":[{"trigger":"t","replacement":"r"}],"added":1}""",
                DictMerge(listOf(Snippet("t", "r")), 1), "[]",
            ) { it.dictMergeSnippets(emptyList(), listOf(Snippet("t", "r"))) },
            Case("dictTriggerTaken", "dictTriggerTaken", "true", true, "\"yes\"") { it.dictTriggerTaken(snippets, 1, "sig") },
        )
    }

    // ---- every method maps its reply -------------------------------------------------------------------------------

    @Test
    fun everyMethodMapsItsReply() {
        for (c in cases) {
            val fresh = FakeNativeApi().also { it.replies[c.native] = it.ok(c.okValue) }
            val actual = c.call(RustTextCore(fresh))
            if (c.member == "defaultConfig") {
                val d = actual as OtConfig
                assertEquals("openrouter", d.aiCleanup.provider)
                assertEquals(false, d.pauseMedia)
                assertEquals(3, d.version)
            } else {
                assertEquals(c.member, c.expected, actual)
            }
            assertEquals(c.member, listOf(c.native), fresh.calls.map { it.first })
        }
    }

    @Test
    fun theCaseTableCoversEveryTextCoreMember() {
        val members = TextCore::class.java.declaredMethods.map { it.name }.filterNot { it == "getAvailable" }.toSet()
        assertEquals(members, cases.map { it.member }.toSet())
        assertEquals(24, cases.size)
    }

    @Test
    fun argumentsReachTheNativeFunctionsInTheContractedShape() {
        api.replies["cleanup"] = api.ok("\"x\"")
        core.cleanup("um hello", cfg, "en", 1200L)
        assertEquals(listOf("um hello", cfg.toCoreJson(), "en", 1200L), api.calls.single().second)

        api.calls.clear()
        core.cleanup("um hello", cfg, null, null)
        assertEquals(listOf("um hello", cfg.toCoreJson(), "", -1L), api.calls.single().second)

        api.calls.clear()
        api.replies["checkTriggerPhrase"] = api.ok("\"\"")
        assertNull(core.checkTriggerPhrase("rewrite this concisely", "off", null))
        assertEquals(listOf("rewrite this concisely", "off", ""), api.calls.single().second)

        api.calls.clear()
        api.replies["cleanupSystemPrompt"] = api.ok("\"p\"")
        core.cleanupSystemPrompt("", null, listOf("Zoe", "a\"b"))
        assertEquals(listOf("", "", """["Zoe","a\"b"]"""), api.calls.single().second)

        api.calls.clear()
        api.replies["rewriteSystemPrompt"] = api.ok("\"p\"")
        core.rewriteSystemPrompt(null, emptyList(), null)
        assertEquals(listOf("", "[]", ""), api.calls.single().second)

        api.calls.clear()
        api.replies["buildSttPrompt"] = api.ok("\"p\"")
        core.buildSttPrompt(listOf("x"), 890)
        assertEquals(listOf("""["x"]""", 890), api.calls.single().second)

        api.calls.clear()
        api.replies["dictTriggerTaken"] = api.ok("false")
        core.dictTriggerTaken(snippets, -1, "sig")
        assertEquals(listOf("""[{"trigger":"my email","replacement":"me@example.com"},{"trigger":"sig","replacement":"Best,\nAlex"}]""", -1, "sig"), api.calls.single().second)
    }

    @Test
    fun userMessageAndValidateSendTheTaskWireNames() {
        api.replies["userMessage"] = api.ok("\"m\"")
        api.replies["validate"] = api.ok("""{"ok":true,"text":"t"}""")
        for ((task, wire) in listOf(LlmTask.CLEANUP to "cleanup", LlmTask.REWRITE to "rewrite", LlmTask.GUIDED_REWRITE to "guided")) {
            api.calls.clear()
            core.userMessage(task, "x")
            core.validate(task, "in", "out")
            assertEquals(listOf("userMessage" to listOf<Any?>(wire, "x"), "validate" to listOf<Any?>(wire, "in", "out")), api.calls)
        }
        assertEquals(ValidationResult(true, "t", null), core.validate(LlmTask.CLEANUP, "in", "out"))
    }

    @Test
    fun anEmptyTriggerProblemMeansUsableAndNonEmptyIsTheMessage() {
        api.replies["checkTriggerPhrase"] = api.ok("\"\"")
        assertNull(core.checkTriggerPhrase("a b c d", "standard", "en"))
        api.replies["checkTriggerPhrase"] = api.ok("\"Type a phrase of at least two words.\"")
        assertEquals("Type a phrase of at least two words.", core.checkTriggerPhrase("x", "standard", "en"))
    }

    @Test
    fun detectRewriteMapsEveryKind() {
        val sent = mapOf(
            "no_match" to RewriteDetection(RewriteDetection.Kind.NO_MATCH, "body", null, "problem"),
            "only_phrase" to RewriteDetection(RewriteDetection.Kind.ONLY_PHRASE, "body", null, "problem"),
            "match" to RewriteDetection(RewriteDetection.Kind.MATCH, "body", null, "problem"),
        )
        for ((kind, expected) in sent) {
            api.replies["detectRewrite"] = api.ok("""{"kind":"$kind","body":"body","instructions":null,"phraseProblem":"problem"}""")
            assertEquals(expected, core.detectRewrite("x", cfg, null))
        }
        api.replies["detectRewrite"] = api.ok("""{"kind":"match","body":"b"}""")
        assertEquals(RewriteDetection(RewriteDetection.Kind.MATCH, "b", null, null), core.detectRewrite("x", cfg, null))
        api.replies["detectRewrite"] = api.ok("""{"kind":"sideways","body":"b"}""")
        assertFailsCore { core.detectRewrite("x", cfg, null) }
    }

    @Test
    fun dictBudgetMapsNullLimitsAndAnAbsentWarning() {
        api.replies["dictBudget"] = api.ok("""{"provider":"Deepgram","maxChars":null,"maxTerms":100,"unused":false,"warning":null,"fitting":2,"total":2}""")
        assertEquals(DictBudget("Deepgram", null, 100, false, null, 2, 2), core.dictBudget(cfg))
        api.replies["dictBudget"] = api.ok("""{"provider":"Corti","maxChars":null,"maxTerms":null,"unused":true,"warning":"x","fitting":0,"total":4}""")
        assertEquals(DictBudget("Corti", null, null, true, "x", 0, 4), core.dictBudget(cfg))
    }

    @Test
    fun theRealRustDefaultConfigDecodesIntoOtConfig() {
        api.replies["defaultConfigJson"] = api.ok(RUST_DEFAULT_CONFIG)
        val d = core.defaultConfig()
        assertEquals("auto", d.language)
        assertEquals("standard", d.fillerMode)
        assertEquals("cloud", d.stt.engine)
        assertEquals("openai", d.stt.provider)
        assertEquals(30_000L, d.stt.timeoutMs)
        assertEquals("rewrite this concisely", d.rewriteTrigger)
        assertTrue(d.aiCleanup.rewriteEnabled)
        assertTrue(d.dictionary.isEmpty())
        assertNull(d.micDeviceAndroid)
    }

    // ---- the Android-only keys never reach Rust ----------------------------------------------------------------------

    @Test
    fun noConfigTakingCallEverSendsAnAndroidOnlyKey() {
        api.replies["cleanup"] = api.ok("\"x\"")
        api.replies["detectRewrite"] = api.ok("""{"kind":"no_match","body":"x"}""")
        api.replies["dictBudget"] = api.ok("""{"provider":"p","unused":false,"fitting":0,"total":0}""")
        core.cleanup("t", cfg, null, null)
        core.detectRewrite("t", cfg, null)
        core.dictBudget(cfg)
        assertEquals(listOf("cleanup", "detectRewrite", "dictBudget"), api.calls.map { it.first })
        assertTrue("the fixture must set the Android-only keys", cfg.micDeviceAndroid != null)
        assertTrue(cfg.bubble != OtConfig().bubble)
        for ((name, args) in api.calls) {
            val sent = args.filterIsInstance<String>().first { it.startsWith("{") }
            val keys = Json.parseToJsonElement(sent).jsonObject.keys
            for (k in ANDROID_ONLY_KEYS) assertFalse("$name sent $k", k in keys)
            assertEquals(name, cfg.toCoreJson(), sent)
            assertTrue(name, "stt" in keys && "dictionary" in keys)
        }
    }

    // ---- failure handling ------------------------------------------------------------------------------------------

    @Test
    fun anOkFalseEnvelopeBecomesACoreExceptionWithTheMessage() {
        for (c in cases) {
            val fresh = FakeNativeApi().also { it.replies[c.native] = it.error("boom: ${c.native}") }
            val e = assertFailsCore { c.call(RustTextCore(fresh)) }
            assertEquals(c.member, "boom: ${c.native}", e.message)
        }
    }

    @Test
    fun anErrorEnvelopeWithoutAMessageStillFails() {
        api.replies["version"] = """{"ok":false}"""
        assertEquals("native text core failed", assertFailsCore { core.version() }.message)
        api.replies["version"] = """{"ok":false,"error":"  "}"""
        assertEquals("native text core failed", assertFailsCore { core.version() }.message)
    }

    @Test
    fun aNullReplyBecomesACoreException() {
        // A real JNI function returns null when it cannot build its Java string; Kotlin does not check that.
        val nullApi = Proxy.newProxyInstance(NativeApi::class.java.classLoader, arrayOf(NativeApi::class.java)) { _, _, _ -> null } as NativeApi
        val nullCore = RustTextCore(nullApi)
        for (c in cases) {
            val e = assertFailsCore { c.call(nullCore) }
            assertEquals(c.member, "native text core returned null", e.message)
        }
    }

    @Test
    fun theFakesNullReplyAlsoBecomesACoreException() {
        for (c in cases) {
            val fresh = FakeNativeApi().also { it.replies[c.native] = null }
            assertFailsCore { c.call(RustTextCore(fresh)) }
        }
    }

    @Test
    fun aMalformedReplyBecomesACoreException() {
        for (garbage in listOf("", "not json", "{", "[]", "\"str\"", "42", "{\"value\":1}", "{\"ok\":\"yes\"}")) {
            for (c in cases) {
                val fresh = FakeNativeApi().also { it.replies[c.native] = garbage }
                assertFailsCore { c.call(RustTextCore(fresh)) }
            }
        }
    }

    @Test
    fun aValueOfTheWrongTypeBecomesACoreException() {
        for (c in cases) {
            val fresh = FakeNativeApi().also { it.replies[c.native] = it.ok(c.wrongValue) }
            val e = assertFailsCore { c.call(RustTextCore(fresh)) }
            assertEquals(c.member, "native text core returned an unexpected value", e.message)
        }
    }

    @Test
    fun aMissingValueIsAnUnexpectedValue() {
        api.replies["cleanup"] = """{"ok":true}"""
        assertFailsCore { core.cleanup("x", cfg, null, null) }
    }

    @Test
    fun unavailableCoreThrowsOnEveryMemberAndNeverCallsNative() {
        assertTrue(core.available)
        RustTextCore.markUnavailable()
        assertFalse(core.available)
        assertFalse(RustTextCore(FakeNativeApi()).available)
        for (c in cases) {
            val e = assertFailsCore { c.call(core) }
            assertEquals(c.member, "native text core is unavailable", e.message)
        }
        assertTrue("no native call may be made", api.calls.isEmpty())
        RustTextCore.resetAvailability()
        assertTrue(core.available)
    }

    @Test
    fun aLinkageErrorMarksTheCoreUnavailable() {
        val broken = Proxy.newProxyInstance(NativeApi::class.java.classLoader, arrayOf(NativeApi::class.java)) { _, _, _ ->
            throw UnsatisfiedLinkError("no libopentalk_android.so")
        } as NativeApi
        val c = RustTextCore(broken)
        assertEquals("native text core is unavailable", assertFailsCore { c.version() }.message)
        assertFalse(c.available)
    }

    @Test
    fun anUnexpectedNativeExceptionIsWrappedWithoutItsMessage() {
        val failing = Proxy.newProxyInstance(NativeApi::class.java.classLoader, arrayOf(NativeApi::class.java)) { _, _, _ ->
            throw IllegalStateException("secret dictated words")
        } as NativeApi
        val e = assertFailsCore { RustTextCore(failing).sanitize("a", "b") }
        assertEquals("native text core call failed (IllegalStateException)", e.message)
        assertFalse(e.message!!.contains("secret"))
        assertTrue("an ordinary exception does not mark the core unavailable", RustTextCore(failing).available)
    }

    @Test
    fun theReplyJsonMayCarryUnicodeAndEscapes() {
        api.replies["cleanup"] = api.ok("\"Caf\\u00e9 \\ud83d\\ude00 \\\"q\\\"\\nline\"")
        assertEquals("Caf\u00e9 \uD83D\uDE00 \"q\"\nline", core.cleanup("x", cfg, null, null))
    }

    private fun assertFailsCore(block: () -> Any?): CoreException {
        val result = try {
            block()
        } catch (e: CoreException) {
            return e
        }
        fail("expected a CoreException, got $result")
        throw AssertionError()
    }

    private companion object {
        const val REGISTRIES_JSON = """{"stt":[{"id":"openai","name":"OpenAI","secret":"openai","keyUrl":"https://platform.openai.com/api-keys","defaultModel":"whisper-1","models":[{"id":"whisper-1","name":"Whisper","desc":"Classic","streaming":false,"streamingOnly":false}]}],"llm":[{"id":"anthropic","name":"Anthropic","baseUrl":"https://api.anthropic.com/v1","secret":"anthropic","keyUrl":"https://console.anthropic.com/settings/keys","enterprise":false,"defaultModel":"claude-haiku-4-5","models":[{"id":"claude-haiku-4-5","name":"claude-haiku-4-5"}]}]}"""

        /** The exact output of Rust `default_config_json()` (captured from the crate at the time of writing). */
        const val RUST_DEFAULT_CONFIG = """{"activation_mode":"tap","ai_cleanup":{"azure_api_version":"2024-10-21","azure_deployment":"","azure_endpoint":"","azure_model":"","bedrock_region":"us-east-1","custom_base_url":"","custom_prompt":"","enabled":false,"models":{},"provider":"openrouter","rewrite_azure_deployment":"","rewrite_enabled":true,"rewrite_models":{},"rewrite_timeout_ms":30000,"timeout_ms":4000,"vertex_location":"us-central1","vertex_project":""},"audio_cues":true,"auto_paste":true,"dictionary":[],"filler_mode":"standard","floating_icon_auto_hide":false,"fuzzy_dictionary":true,"history_enabled":true,"history_retention_days":0,"hotkey":"Control+Super","keep_failed_audio":true,"keep_in_clipboard":false,"language":"auto","mic_device_id":null,"mic_device_label":null,"mic_warm_hold_secs":300,"mute_system_audio":true,"panel_position":"bottom-right","pause_media":false,"rewrite_trigger":"rewrite this concisely","save_discarded":false,"show_app_bubble":true,"smart_spacing":true,"snippets":[],"spoken_line_breaks":false,"start_minimized":false,"stt":{"corti_environment":"us","corti_tenant":"base","custom_base_url":"","custom_model":"whisper-1","engine":"cloud","local_model":"","models":{},"prefer_streaming":false,"provider":"openai","timeout_ms":30000},"suppress_start_menu":true,"theme":"auto","version":3}"""
    }
}
