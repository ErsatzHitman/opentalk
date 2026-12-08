package com.opentalk.android.llm

import com.opentalk.android.api.CoreException
import com.opentalk.android.api.HttpBody
import com.opentalk.android.api.HttpException
import com.opentalk.android.api.HttpRequest
import com.opentalk.android.api.HttpResponse
import com.opentalk.android.api.HttpTransport
import com.opentalk.android.api.LlmModelInfo
import com.opentalk.android.api.LlmProviderInfo
import com.opentalk.android.api.Registries
import com.opentalk.android.model.AiCleanupConfig
import com.opentalk.android.model.LlmError
import com.opentalk.android.model.LlmException
import com.opentalk.android.model.LlmProviderId
import com.opentalk.android.model.LlmTask
import com.opentalk.android.model.OtConfig
import com.opentalk.android.testing.FakeHttpTransport
import com.opentalk.android.testing.FakeLog
import com.opentalk.android.testing.FakeSecretStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultLlmClientTest {
    private val log = FakeLog()

    @Before fun setUp() { log.install() }

    @After fun tearDown() { log.uninstall() }

    private val http = FakeHttpTransport()
    private val keyed = FakeSecretStore(
        mapOf(
            "openai" to "sk-openai-key-12345",
            "anthropic" to "sk-ant-key-12345",
            "gemini" to "AIza-gemini-key-123",
            "groq" to "gsk_groq_key_12345",
            "openrouter" to "sk-or-key-12345",
            "azure_openai" to "azure-key-12345",
        ),
    )
    private val client = DefaultLlmClient(http, keyed)

    private fun cfg(
        provider: LlmProviderId,
        model: String? = null,
        rewriteModel: String? = null,
        edit: AiCleanupConfig.() -> AiCleanupConfig = { this },
    ): OtConfig {
        var ai = AiCleanupConfig(
            enabled = true,
            provider = provider.wire,
            models = listOfNotNull(model?.let { provider.wire to it }).toMap(),
            rewriteModels = listOfNotNull(rewriteModel?.let { provider.wire to it }).toMap(),
        )
        ai = ai.edit()
        return OtConfig(aiCleanup = ai)
    }

    private fun reqBody(i: Int = 0): JsonObject =
        Json.parseToJsonElement((http.requests[i].body as HttpBody.Bytes).bytes.decodeToString()).jsonObject

    private val user = "<transcript>\nhello there\n</transcript>\n\nOutput only the cleaned transcript."

    private suspend fun fails(c: OtConfig, task: LlmTask = LlmTask.CLEANUP): LlmError =
        try {
            client.complete(task, c, "SYS", user)
            throw AssertionError("expected an LlmException")
        } catch (e: LlmException) {
            e.error
        }

    // ---- request routing -------------------------------------------------------------------------------------------------

    @Test
    fun openAiResponses() = runTest {
        http.enqueue(FakeHttpTransport.json(200, """{"output_text":"Hi there."}"""))
        assertEquals("Hi there.", client.complete(LlmTask.CLEANUP, cfg(LlmProviderId.OPENAI), "SYS", user))
        val r = http.requests.single()
        assertEquals("POST", r.method)
        assertEquals("https://api.openai.com/v1/responses", r.url)
        assertEquals("Bearer sk-openai-key-12345", r.headers["Authorization"])
        assertEquals("application/json", (r.body as HttpBody.Bytes).contentType)
        assertEquals(4_000L, r.timeoutMs)
        val b = reqBody()
        assertEquals("\"gpt-5-nano\"", b["model"].toString())
        assertEquals("4096", b["max_output_tokens"].toString())
        assertEquals("\"minimal\"", b["reasoning"]!!.jsonObject["effort"].toString())
    }

    @Test
    fun anthropic() = runTest {
        http.enqueue(FakeHttpTransport.json(200, """{"content":[{"type":"text","text":"Hi there."}]}"""))
        assertEquals("Hi there.", client.complete(LlmTask.CLEANUP, cfg(LlmProviderId.ANTHROPIC), "SYS", user))
        val r = http.requests.single()
        assertEquals("https://api.anthropic.com/v1/messages", r.url)
        assertEquals("sk-ant-key-12345", r.headers["x-api-key"])
        assertEquals("2023-06-01", r.headers["anthropic-version"])
        assertEquals("0", reqBody()["temperature"].toString())
    }

    @Test
    fun gemini() = runTest {
        http.enqueue(FakeHttpTransport.json(200, """{"candidates":[{"content":{"parts":[{"text":"Hi there."}]}}]}"""))
        assertEquals("Hi there.", client.complete(LlmTask.CLEANUP, cfg(LlmProviderId.GEMINI), "SYS", user))
        val r = http.requests.single()
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent", r.url)
        assertEquals("AIza-gemini-key-123", r.headers["x-goog-api-key"])
    }

    @Test
    fun groqAndOpenRouterUseChatCompletions() = runTest {
        val chat = """{"choices":[{"message":{"content":"Hi there."}}]}"""
        http.enqueue(FakeHttpTransport.json(200, chat)).enqueue(FakeHttpTransport.json(200, chat))
        client.complete(LlmTask.CLEANUP, cfg(LlmProviderId.GROQ), "SYS", user)
        client.complete(LlmTask.CLEANUP, cfg(LlmProviderId.OPENROUTER), "SYS", user)
        assertEquals("https://api.groq.com/openai/v1/chat/completions", http.requests[0].url)
        assertEquals("\"low\"", reqBody(0)["reasoning_effort"].toString())
        assertEquals("https://openrouter.ai/api/v1/chat/completions", http.requests[1].url)
        assertEquals("OpenTalk", http.requests[1].headers["X-Title"])
        assertEquals("""{"enabled":false}""", reqBody(1)["reasoning"].toString())
    }

    @Test
    fun customUsesItsOwnBaseUrlAndNeedsNoKey() = runTest {
        http.enqueue(FakeHttpTransport.json(200, """{"choices":[{"message":{"content":"Hi there."}}]}"""))
        val c = cfg(LlmProviderId.CUSTOM, model = "llama-3") { copy(customBaseUrl = "  http://192.168.1.5:8080/v1/  ") }
        assertEquals("Hi there.", client.complete(LlmTask.CLEANUP, c, "SYS", user))
        val r = http.requests.single()
        assertEquals("http://192.168.1.5:8080/v1/chat/completions", r.url)
        assertFalse(r.headers.containsKey("Authorization"))
    }

    @Test
    fun customSendsTheCustomKeyWhenSaved() = runTest {
        val store = FakeSecretStore(mapOf("custom_llm" to "custom-key-12345"))
        val c = DefaultLlmClient(http, store)
        http.enqueue(FakeHttpTransport.json(200, """{"choices":[{"message":{"content":"ok"}}]}"""))
        c.complete(LlmTask.CLEANUP, cfg(LlmProviderId.CUSTOM, "m") { copy(customBaseUrl = "https://llm.example.com/v1") }, "SYS", user)
        assertEquals("Bearer custom-key-12345", http.requests.single().headers["Authorization"])
    }

    @Test
    fun azure() = runTest {
        http.enqueue(FakeHttpTransport.json(200, """{"choices":[{"message":{"content":"Hi there."}}]}"""))
        val c = cfg(LlmProviderId.AZURE_OPENAI) {
            copy(azureEndpoint = "res.openai.azure.com", azureDeployment = "my dep", azureApiVersion = " ", azureModel = "gpt-4.1-mini")
        }
        assertEquals("Hi there.", client.complete(LlmTask.CLEANUP, c, "SYS", user))
        val r = http.requests.single()
        assertEquals("https://res.openai.azure.com/openai/deployments/my%20dep/chat/completions?api-version=2024-10-21", r.url)
        assertEquals("azure-key-12345", r.headers["api-key"])
        assertEquals("256", reqBody()["max_tokens"].toString())
    }

    @Test
    fun azureRewriteUsesTheRewriteDeploymentAndTheAzureModelDecidesTheShape() = runTest {
        http.enqueue(FakeHttpTransport.json(200, """{"choices":[{"message":{"content":"Hi there."}}]}"""))
        val c = cfg(LlmProviderId.AZURE_OPENAI) {
            copy(
                azureEndpoint = "https://res.openai.azure.com", azureDeployment = "cleanup", rewriteAzureDeployment = "rewrite-dep",
                azureModel = "gpt-5-mini", azureApiVersion = "2025-04-01-preview",
            )
        }
        client.complete(LlmTask.REWRITE, c, "SYS", user)
        val r = http.requests.single()
        assertTrue(r.url, r.url.contains("/deployments/rewrite-dep/"))
        val b = reqBody()
        assertEquals("4096", b["max_completion_tokens"].toString())
        assertEquals("\"minimal\"", b["reasoning_effort"].toString())
        // the cleanup task still uses the cleanup deployment
        http.enqueue(FakeHttpTransport.json(200, """{"choices":[{"message":{"content":"Hi there."}}]}"""))
        client.complete(LlmTask.CLEANUP, c, "SYS", user)
        assertTrue(http.requests[1].url.contains("/deployments/cleanup/"))
    }

    @Test
    fun azureFallsBackToTheModelAsDeployment() = runTest {
        http.enqueue(FakeHttpTransport.json(200, """{"choices":[{"message":{"content":"ok"}}]}"""))
        client.complete(LlmTask.CLEANUP, cfg(LlmProviderId.AZURE_OPENAI, model = "gpt-4.1-mini") { copy(azureEndpoint = "https://r.openai.azure.com") }, "S", user)
        assertTrue(http.requests.single().url.contains("/deployments/gpt-4.1-mini/"))
    }

    @Test
    fun azureAdaptiveRetryHappensInsideOneCompleteCall() = runTest {
        http.enqueue(FakeHttpTransport.json(400, """{"error":{"code":"unsupported_parameter","message":"max_tokens is not supported"}}"""))
            .enqueue(FakeHttpTransport.json(200, """{"choices":[{"message":{"content":"Hi there."}}]}"""))
        val c = cfg(LlmProviderId.AZURE_OPENAI) { copy(azureEndpoint = "https://r.openai.azure.com", azureDeployment = "cleanup") }
        assertEquals("Hi there.", client.complete(LlmTask.CLEANUP, c, "SYS", user))
        assertEquals(2, http.requests.size)
        assertTrue("max_completion_tokens" in reqBody(1))
    }

    // ---- model selection ------------------------------------------------------------------------------------------------------

    @Test
    fun cleanupAndRewriteTasksPickTheirOwnModel() = runTest {
        val c = cfg(LlmProviderId.GROQ, model = "clean/model", rewriteModel = "rewrite/model")
        val chat = FakeHttpTransport.json(200, """{"choices":[{"message":{"content":"ok"}}]}""")
        http.default = { chat }
        client.complete(LlmTask.CLEANUP, c, "S", user)
        client.complete(LlmTask.REWRITE, c, "S", user)
        client.complete(LlmTask.GUIDED_REWRITE, c, "S", user)
        assertEquals(
            listOf("\"clean/model\"", "\"rewrite/model\"", "\"rewrite/model\""),
            http.requests.indices.map { reqBody(it)["model"].toString() },
        )
    }

    @Test
    fun blankConfiguredModelFallsBackToTheRegistryDefault() = runTest {
        http.default = { FakeHttpTransport.json(200, """{"choices":[{"message":{"content":"ok"}}]}""") }
        client.complete(LlmTask.REWRITE, cfg(LlmProviderId.GROQ, rewriteModel = "   "), "S", user)
        assertEquals("\"openai/gpt-oss-20b\"", reqBody()["model"].toString())
    }

    @Test
    fun theRustRegistryOverridesTheBuiltInTable() = runTest {
        var reads = 0
        val reg = Registries(
            emptyList(),
            listOf(
                LlmProviderInfo(
                    "groq", "Groq", "https://proxy.example.com/groq/v1/", "groq_alt", "", false,
                    listOf(LlmModelInfo("m1", "m1")), "m1",
                ),
            ),
        )
        val c = DefaultLlmClient(http, FakeSecretStore(mapOf("groq_alt" to "alt-key-123456789")), { reads++; reg })
        http.default = { FakeHttpTransport.json(200, """{"choices":[{"message":{"content":"ok"}}]}""") }
        c.complete(LlmTask.CLEANUP, cfg(LlmProviderId.GROQ), "S", user)
        c.complete(LlmTask.CLEANUP, cfg(LlmProviderId.GROQ), "S", user)
        assertEquals("https://proxy.example.com/groq/v1/chat/completions", http.requests[0].url)
        assertEquals("Bearer alt-key-123456789", http.requests[0].headers["Authorization"])
        assertEquals("\"m1\"", reqBody()["model"].toString())
        assertEquals("the registry is read once", 1, reads)
    }

    @Test
    fun aFailingRegistryFallsBackToTheBuiltInTable() = runTest {
        val c = DefaultLlmClient(http, keyed, { throw CoreException("native library missing") })
        http.enqueue(FakeHttpTransport.json(200, """{"output_text":"ok"}"""))
        assertEquals("ok", c.complete(LlmTask.CLEANUP, cfg(LlmProviderId.OPENAI), "S", user))
        assertEquals("https://api.openai.com/v1/responses", http.requests.single().url)
    }

    // ---- not configured ------------------------------------------------------------------------------------------------------

    @Test
    fun blankKeyIsNotConfigured() = runTest {
        for (blank in listOf(null, "", "   ")) {
            val c = DefaultLlmClient(http, FakeSecretStore(if (blank == null) emptyMap() else mapOf("openai" to blank)))
            val e = try { c.complete(LlmTask.CLEANUP, cfg(LlmProviderId.OPENAI), "S", user); null } catch (e: LlmException) { e.error }
            assertEquals(LlmError.NotConfigured, e)
        }
        assertEquals(0, http.requests.size)
    }

    @Test
    fun otherNotConfiguredCases() = runTest {
        assertEquals(LlmError.NotConfigured, fails(cfg(LlmProviderId.OPENAI).let { it.copy(aiCleanup = it.aiCleanup.copy(provider = "nonsense")) }))
        // Custom: no base URL / no model
        assertEquals(LlmError.NotConfigured, fails(cfg(LlmProviderId.CUSTOM, "llama")))
        assertEquals(LlmError.NotConfigured, fails(cfg(LlmProviderId.CUSTOM) { copy(customBaseUrl = "http://127.0.0.1:1/v1") }))
        assertEquals(LlmError.NotConfigured, fails(cfg(LlmProviderId.CUSTOM, "  ") { copy(customBaseUrl = "http://127.0.0.1:1/v1") }))
        // Azure: no endpoint / http endpoint / no deployment and no model / no key
        assertEquals(LlmError.NotConfigured, fails(cfg(LlmProviderId.AZURE_OPENAI) { copy(azureDeployment = "d") }))
        assertEquals(LlmError.NotConfigured, fails(cfg(LlmProviderId.AZURE_OPENAI) { copy(azureEndpoint = "http://r.openai.azure.com", azureDeployment = "d") }))
        assertEquals(LlmError.NotConfigured, fails(cfg(LlmProviderId.AZURE_OPENAI) { copy(azureEndpoint = "https://r.openai.azure.com") }))
        assertEquals(0, http.requests.size)
    }

    @Test
    fun azureWithoutAKeyIsNotConfigured() = runTest {
        val c = DefaultLlmClient(http, FakeSecretStore())
        val e = try {
            c.complete(LlmTask.CLEANUP, cfg(LlmProviderId.AZURE_OPENAI) { copy(azureEndpoint = "https://r.openai.azure.com", azureDeployment = "d") }, "S", user)
            null
        } catch (e: LlmException) { e.error }
        assertEquals(LlmError.NotConfigured, e)
    }

    @Test
    fun customHttpToAPublicHostIsRejectedByUrlPolicy() = runTest {
        val e = fails(cfg(LlmProviderId.CUSTOM, "m") { copy(customBaseUrl = "http://api.example.com/v1") })
        assertEquals(LlmError.NotConfigured, e)
        assertEquals(0, http.requests.size)
        assertFalse(log.messages().any { "example.com" in it })
        for (ok in listOf("https://api.example.com/v1", "http://10.0.0.5/v1", "http://localhost:11434/v1", "http://[::1]:8080/v1", "http://box.local/v1")) {
            http.enqueue(FakeHttpTransport.json(200, """{"choices":[{"message":{"content":"ok"}}]}"""))
            assertEquals("ok", client.complete(LlmTask.CLEANUP, cfg(LlmProviderId.CUSTOM, "m") { copy(customBaseUrl = ok) }, "S", user))
        }
    }

    @Test
    fun bedrockAndVertexAreNotConfigured() = runTest {
        for (p in listOf(LlmProviderId.BEDROCK, LlmProviderId.VERTEX)) {
            for (t in LlmTask.entries) {
                assertEquals("$p $t", LlmError.NotConfigured, fails(cfg(p, "any-model") { copy(vertexProject = "p", bedrockRegion = "us-east-1") }, t))
            }
        }
        assertEquals(0, http.requests.size)
    }

    // ---- errors and parsing ---------------------------------------------------------------------------------------------------

    @Test
    fun httpErrorsKeepStatusAndARedactedDetail() = runTest {
        http.enqueue(FakeHttpTransport.json(401, """{"error":{"message":"Incorrect API key provided: sk-openai-key-12345."}}"""))
        assertEquals(LlmError.Http(401, "Incorrect API key provided: [redacted]."), fails(cfg(LlmProviderId.OPENAI)))
        http.enqueue(FakeHttpTransport.json(500, "gateway\n  timeout"))
        assertEquals(LlmError.Http(500, "gateway timeout"), fails(cfg(LlmProviderId.GROQ)))
        // no retry: one request per call
        assertEquals(2, http.requests.size)
    }

    @Test
    fun a2xxBodyWithAnErrorBecomesHttp() = runTest {
        http.enqueue(FakeHttpTransport.json(200, """{"error":{"code":429,"message":"rate limited"}}"""))
        assertEquals(LlmError.Http(429, "rate limited"), fails(cfg(LlmProviderId.OPENROUTER)))
        http.enqueue(FakeHttpTransport.json(200, """{"error":{"message":"upstream"}}"""))
        assertEquals(LlmError.Http(502, "upstream"), fails(cfg(LlmProviderId.OPENROUTER)))
    }

    @Test
    fun emptyAndNonJsonAnswersAreInvalidOutput() = runTest {
        http.enqueue(FakeHttpTransport.json(200, "<html>hi</html>"))
        assertEquals(LlmError.InvalidOutput("response was not JSON"), fails(cfg(LlmProviderId.OPENAI)))
        http.enqueue(FakeHttpTransport.json(200, """{"choices":[{"message":{"content":""},"finish_reason":"length"}]}"""))
        assertEquals(LlmError.InvalidOutput("empty completion (length)"), fails(cfg(LlmProviderId.GROQ)))
    }

    @Test
    fun transportFailures() = runTest {
        http.enqueueFailure(timeout = true)
        assertEquals(LlmError.Timeout, fails(cfg(LlmProviderId.OPENAI)))
        http.enqueueFailure(timeout = false, message = "unreachable sk-openai-key-12345")
        assertEquals(LlmError.Network("unreachable [redacted]"), fails(cfg(LlmProviderId.OPENAI)))
    }

    // ---- output budget -------------------------------------------------------------------------------------------------------

    @Test
    fun outputBudgetFollowsTheDictatedTextNotTheWrapper() = runTest {
        http.default = { FakeHttpTransport.json(200, """{"choices":[{"message":{"content":"ok"}}]}""") }
        val c = cfg(LlmProviderId.GROQ, "m")
        val text = "a".repeat(2000)
        val wrapped = "<transcript>\n$text\n</transcript>\n\nOutput only the cleaned transcript."
        client.complete(LlmTask.CLEANUP, c, "S", wrapped)
        client.complete(LlmTask.GUIDED_REWRITE, c, "S", wrapped)
        client.complete(LlmTask.CLEANUP, c, "S", "not wrapped")
        client.complete(LlmTask.CLEANUP, c, "S", "x".repeat(20_000))
        assertEquals(listOf("4000", "8000", "1024", "16384"), http.requests.indices.map { reqBody(it)["max_tokens"].toString() })
        assertEquals(2000, DefaultLlmClient.inputChars(wrapped))
        assertEquals(2, DefaultLlmClient.inputChars("<transcript>\n😀😀\n</transcript>"))
    }

    // ---- timeouts (virtual time) -----------------------------------------------------------------------------------------------

    /** A server that never answers; the transport honours cancellation like OkHttp's callTimeout would. */
    private class StallingTransport : HttpTransport {
        val requests = mutableListOf<HttpRequest>()
        override suspend fun execute(req: HttpRequest): HttpResponse {
            requests += req
            delay(Long.MAX_VALUE / 4)
            throw HttpException(false, "unreachable")
        }
        override fun prewarm(url: String) = Unit
    }

    private suspend fun kotlinx.coroutines.test.TestScope.stalls(task: LlmTask, ai: AiCleanupConfig.() -> AiCleanupConfig): Long {
        val t = StallingTransport()
        val c = DefaultLlmClient(t, keyed)
        val before = currentTime
        val e = try {
            c.complete(task, cfg(LlmProviderId.GROQ, "m", edit = ai), "S", user)
            null
        } catch (e: LlmException) { e.error }
        assertEquals(LlmError.Timeout, e)
        return currentTime - before
    }

    @Test
    fun hardGuardFiresAtTimeoutPlus300Ms() = runTest {
        assertEquals(4_300L, stalls(LlmTask.CLEANUP) { copy(timeoutMs = 0) })
        assertEquals(1_300L, stalls(LlmTask.CLEANUP) { copy(timeoutMs = 1_000) })
        assertEquals(30_300L, stalls(LlmTask.REWRITE) { copy(rewriteTimeoutMs = 0) })
        assertEquals(30_300L, stalls(LlmTask.GUIDED_REWRITE) { copy(rewriteTimeoutMs = 0) })
        assertEquals(550L, stalls(LlmTask.REWRITE) { copy(rewriteTimeoutMs = 100) })
        assertEquals(60_300L, stalls(LlmTask.REWRITE) { copy(rewriteTimeoutMs = 600_000) })
        assertEquals(20_300L, stalls(LlmTask.REWRITE) { copy(rewriteTimeoutMs = 20_000, timeoutMs = 1) })
    }

    @Test
    fun theRequestCarriesTheDerivedDeadlineToTheTransport() = runTest {
        http.default = { FakeHttpTransport.json(200, """{"choices":[{"message":{"content":"ok"}}]}""") }
        client.complete(LlmTask.CLEANUP, cfg(LlmProviderId.GROQ, "m") { copy(timeoutMs = 0) }, "S", user)
        client.complete(LlmTask.REWRITE, cfg(LlmProviderId.GROQ, "m") { copy(rewriteTimeoutMs = 5) }, "S", user)
        assertEquals(listOf(4_000L, 250L), http.requests.map { it.timeoutMs })
    }

    @Test
    fun aFastAnswerIsNotCutOff() = runTest {
        val slow = object : HttpTransport {
            override suspend fun execute(req: HttpRequest): HttpResponse {
                delay(3_500)
                return FakeHttpTransport.json(200, """{"choices":[{"message":{"content":"late but fine"}}]}""")
            }
            override fun prewarm(url: String) = Unit
        }
        assertEquals("late but fine", DefaultLlmClient(slow, keyed).complete(LlmTask.CLEANUP, cfg(LlmProviderId.GROQ, "m"), "S", user))
        assertEquals(3_500L, currentTime)
    }

    @Test
    fun theAzureRetryAlsoFallsUnderTheHardGuard() = runTest {
        val t = StallingTransport()
        val c = cfg(LlmProviderId.AZURE_OPENAI) { copy(azureEndpoint = "https://r.openai.azure.com", azureDeployment = "d", timeoutMs = 2_000) }
        val e = try { DefaultLlmClient(t, keyed).complete(LlmTask.CLEANUP, c, "S", user); null } catch (e: LlmException) { e.error }
        assertEquals(LlmError.Timeout, e)
        assertEquals(2_300L, currentTime)
    }

    // ---- prewarm -------------------------------------------------------------------------------------------------------------

    @Test
    fun prewarmOpensTheProviderOrigin() {
        client.prewarm(cfg(LlmProviderId.OPENAI))
        client.prewarm(cfg(LlmProviderId.GEMINI))
        client.prewarm(cfg(LlmProviderId.OPENROUTER))
        assertEquals(
            listOf("https://api.openai.com", "https://generativelanguage.googleapis.com", "https://openrouter.ai"),
            http.prewarmed,
        )
    }

    @Test
    fun prewarmNeedsCleanupOrARewriteTrigger() {
        val off = cfg(LlmProviderId.OPENAI) { copy(enabled = false) }
        client.prewarm(off.copy(aiCleanup = off.aiCleanup.copy(rewriteEnabled = false)))
        client.prewarm(off.copy(rewriteTrigger = "  ", aiCleanup = off.aiCleanup.copy(rewriteEnabled = true)))
        assertEquals(emptyList<String>(), http.prewarmed)
        // cleanup off but a rewrite trigger set: still warm
        client.prewarm(off.copy(rewriteTrigger = "rewrite this concisely"))
        assertEquals(listOf("https://api.openai.com"), http.prewarmed)
    }

    @Test
    fun prewarmSkipsEnterpriseNoKeyAndNonHttps() {
        client.prewarm(cfg(LlmProviderId.AZURE_OPENAI) { copy(azureEndpoint = "https://r.openai.azure.com") })
        client.prewarm(cfg(LlmProviderId.BEDROCK))
        client.prewarm(cfg(LlmProviderId.VERTEX))
        DefaultLlmClient(http, FakeSecretStore()).prewarm(cfg(LlmProviderId.OPENAI))
        DefaultLlmClient(http, FakeSecretStore(mapOf("openai" to "  "))).prewarm(cfg(LlmProviderId.OPENAI))
        val custom = DefaultLlmClient(http, FakeSecretStore(mapOf("custom_llm" to "k-123456789")))
        custom.prewarm(cfg(LlmProviderId.CUSTOM, "m") { copy(customBaseUrl = "http://192.168.1.5:8080/v1") })
        custom.prewarm(cfg(LlmProviderId.CUSTOM, "m") { copy(customBaseUrl = "") })
        custom.prewarm(cfg(LlmProviderId.CUSTOM, "m") { copy(customBaseUrl = "not a url") })
        assertEquals(emptyList<String>(), http.prewarmed)
        custom.prewarm(cfg(LlmProviderId.CUSTOM, "m") { copy(customBaseUrl = "https://llm.example.com:8443/v1/") })
        assertEquals(listOf("https://llm.example.com:8443"), http.prewarmed)
    }

    @Test
    fun noLogLineCarriesAKeyOrTheDictatedText() = runTest {
        http.enqueue(FakeHttpTransport.json(200, """{"output_text":"reply text"}"""))
        client.complete(LlmTask.CLEANUP, cfg(LlmProviderId.OPENAI), "SYS prompt", user)
        val all = log.messages().joinToString("\n")
        assertFalse(all.contains("sk-openai-key-12345"))
        assertFalse(all.contains("hello there"))
        assertFalse(all.contains("reply text"))
    }
}
