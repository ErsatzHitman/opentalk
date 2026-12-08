package com.opentalk.android.stt

import com.opentalk.android.api.CoreException
import com.opentalk.android.api.HttpBody
import com.opentalk.android.api.HttpResponse
import com.opentalk.android.api.Registries
import com.opentalk.android.api.SttModelInfo
import com.opentalk.android.api.SttProviderInfo
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.Snippet
import com.opentalk.android.model.SttConfig
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import com.opentalk.android.model.Transcript
import com.opentalk.android.testing.FakeHttpTransport
import com.opentalk.android.testing.FakeLog
import com.opentalk.android.testing.FakeSecretStore
import com.opentalk.android.testing.FakeTextCore
import com.opentalk.android.testing.Fixtures
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DefaultSttServiceTest {
    private val http = FakeHttpTransport()
    private val core = FakeTextCore()
    private val log = FakeLog()
    private val audio = PcmAudio(shortArrayOf(1, 2, 3, 4))

    @Before
    fun setUp() {
        log.install()
    }

    @After
    fun tearDown() {
        log.uninstall()
    }

    private fun service(vararg secrets: Pair<String, String>) = DefaultSttService(http, FakeSecretStore(secrets.toMap()), core)

    private fun cfg(provider: String = "openai", configure: (SttConfig) -> SttConfig = { it }, base: OtConfig = OtConfig()) =
        base.copy(stt = configure(base.stt.copy(provider = provider)))

    private fun ok(body: String) = FakeHttpTransport.json(200, body)

    private fun transcribe(s: DefaultSttService, cfg: OtConfig, pcm: PcmAudio = audio): Transcript = runBlocking { s.transcribe(pcm, cfg) }

    private fun failure(s: DefaultSttService, cfg: OtConfig, pcm: PcmAudio = audio): SttException = try {
        transcribe(s, cfg, pcm)
        throw AssertionError("expected an SttException")
    } catch (e: SttException) {
        e
    }

    // ---- happy path / options -----------------------------------------------------------------------------------

    @Test
    fun transcribesTrimsTheTextAndBuildsTheOptionsFromTheConfig() {
        http.enqueue(ok("""{"text":" Hello world. ","language":"en"}"""))
        val s = service("openai" to "sk-test-123456")
        val config = cfg(base = OtConfig(language = "de-AT", dictionary = listOf("Priya"), snippets = listOf(Snippet("sig", "Best")))) .let {
            it.copy(stt = it.stt.copy(timeoutMs = 45_000))
        }
        val t = transcribe(s, config)
        assertEquals("Hello world.", t.text)
        assertEquals("en", t.detectedLanguage)
        assertEquals("openai", t.provider)
        assertEquals("gpt-4o-mini-transcribe", t.model)
        val r = http.requests.single()
        assertEquals("https://api.openai.com/v1/audio/transcriptions", r.url)
        assertEquals(mapOf("Authorization" to "Bearer sk-test-123456"), r.headers)
        assertEquals(45_000L, r.timeoutMs)
        assertEquals(SttTestSupport.names(r), listOf("file", "model", "language", "prompt"))
        assertEquals(listOf("de"), SttTestSupport.texts(r, "language"))
        assertEquals(listOf("Priya, sig"), SttTestSupport.texts(r, "prompt")) // hintWords = dictionary + snippet triggers
        assertEquals(Wav.encode(audio.samples).toList(), SttTestSupport.file(r).bytes.toList())
    }

    @Test
    fun zeroTimeoutMeansThirtySecondsAndAutoLanguageIsOmitted() {
        http.enqueue(ok("""{"text":"x"}"""))
        transcribe(service("openai" to "sk-test-123456"), cfg(configure = { it.copy(timeoutMs = 0) }, base = OtConfig(language = "auto")))
        val r = http.requests.single()
        assertEquals(30_000L, r.timeoutMs)
        assertEquals(listOf("file", "model"), SttTestSupport.names(r))
    }

    @Test
    fun theConfiguredModelIsUsedAndAStreamingOnlyOneFallsBackToTheBatchDefault() {
        http.enqueue(ok("""{"text":"x"}"""))
        val s = service("gemini" to "AIzaSy-test-key", "openai" to "sk-test-123456")
        transcribe(s, cfg("openai", { it.copy(models = mapOf("openai" to "whisper-1")) }))
        assertEquals(listOf("whisper-1"), SttTestSupport.texts(http.requests[0], "model"))
        http.enqueue(ok("""{"status":"completed","output_text":"z"}"""))
        val t = transcribe(s, cfg("gemini", { it.copy(models = mapOf("gemini" to "gemini-3.5-transcribe-live")) }))
        assertEquals("gemini-3.5-transcribe", t.model)
        assertTrue(SttTestSupport.jsonBody(http.requests.last()).startsWith("""{"model":"gemini-3.5-transcribe","input":"""))
    }

    @Test
    fun customUsesCustomModelAndAnOptionalKey() {
        http.enqueue(ok("""{"text":"custom text"}"""))
        val c = cfg("custom", { it.copy(customBaseUrl = "http://localhost:11434/v1", customModel = "") })
        val t = transcribe(service(), c)
        assertEquals("custom text", t.text)
        assertEquals("whisper-1", t.model)
        assertEquals("custom", t.provider)
        val r = http.requests.single()
        assertEquals("http://localhost:11434/v1/audio/transcriptions", r.url)
        assertTrue("no key, no Authorization", r.headers.isEmpty())
        // with a key
        http.enqueue(ok("""{"text":"x"}"""))
        transcribe(service("custom_stt" to "ck-12345678"), c)
        assertEquals(mapOf("Authorization" to "Bearer ck-12345678"), http.requests.last().headers)
    }

    @Test
    fun cortiReadsClientIdAndSecretFromTheSecretStoreAndTheEnvironmentFromTheConfig() {
        http.enqueue(ok("""{"access_token":"tok-0123456789"}"""))
            .enqueue(ok("""{"interactionId":"i1"}"""))
            .enqueue(ok("""{"recordingId":"r1"}"""))
            .enqueue(ok("""{"transcripts":[{"text":"Corti text"}]}"""))
        val s = service("corti_client_id" to "cid-1", "corti_client_secret" to "csecret-1")
        val t = transcribe(s, cfg("corti", { it.copy(cortiEnvironment = " EU ", cortiTenant = " acme ") }))
        assertEquals("Corti text", t.text)
        assertEquals("https://auth.eu.corti.app/realms/acme/protocol/openid-connect/token", http.requests[0].url)
        assertEquals("https://api.eu.corti.app/v2/interactions/", http.requests[1].url)
    }

    // ---- streaming-only, empty audio, trimmed-empty ------------------------------------------------------------

    @Test
    fun aStreamingOnlyModelMakesNoHttpCall() {
        // Gemini whose registry only lists the live model: sttModel can only return it, so dispatch must refuse it.
        core.registriesResult = Registries(
            stt = listOf(
                SttProviderInfo(
                    "gemini", "Gemini", "gemini", "https://aistudio.google.com/apikey",
                    listOf(SttModelInfo("gemini-3.5-transcribe-live", "Live", "Live", streaming = true, streamingOnly = true)),
                    "gemini-3.5-transcribe-live",
                ),
            ),
            llm = emptyList(),
        )
        val e = failure(service("gemini" to "AIzaSy-test-key"), cfg("gemini"))
        assertEquals(SttErrorCode.STREAMING_ONLY, e.code)
        assertEquals("Gemini gemini-3.5-transcribe-live only supports live transcription, which isn't available in this app. Choose another model.", e.userMessage)
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun assemblyAiIsStreamingOnlyAndNeverHitsTheNetwork() {
        val e = failure(service("assemblyai" to "aai-key-12345678"), cfg("assemblyai"))
        assertEquals(SttErrorCode.STREAMING_ONLY, e.code)
        assertEquals("AssemblyAI universal-streaming-english only supports live transcription, which isn't available in this app. Choose another model.", e.userMessage)
        assertFalse(e.userMessage.contains("Turn on streaming", ignoreCase = true))
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun emptyAudioIsNoSpeechWithoutANetworkCall() {
        val e = failure(service("openai" to "sk-test-123456"), cfg(), PcmAudio(ShortArray(0)))
        assertEquals(SttErrorCode.NO_SPEECH, e.code)
        assertEquals("No audio detected", e.userMessage)
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun aBlankTranscriptIsNoSpeech() {
        http.enqueue(ok("""{"text":"   "}"""))
        val e = failure(service("openai" to "sk-test-123456"), cfg())
        assertEquals(SttErrorCode.NO_SPEECH, e.code)
    }

    // ---- echo filter -------------------------------------------------------------------------------------------

    @Test
    fun theDictionaryEchoFilterGivesNoSpeech() {
        var seen: Pair<String, String>? = null
        core.echoResult = { text, prompt -> seen = text to prompt; true }
        http.enqueue(ok("""{"text":"Priya, OpenTalk"}"""))
        val e = failure(service("openai" to "sk-test-123456"), cfg(base = OtConfig(dictionary = listOf("Priya", "OpenTalk"))))
        assertEquals(SttErrorCode.NO_SPEECH, e.code)
        assertEquals("Priya, OpenTalk" to "Priya, OpenTalk", seen)
        assertTrue(core.calls.contains("isPromptEcho"))
    }

    @Test
    fun theEchoFilterIsSkippedWithoutHintsAndPassesRealSpeech() {
        core.echoResult = { _, _ -> true }
        http.enqueue(ok("""{"text":"hello"}"""))
        assertEquals("hello", transcribe(service("openai" to "sk-test-123456"), cfg()).text)
        assertFalse("no hints: no echo check", core.calls.contains("isPromptEcho"))
        core.echoResult = { _, _ -> false }
        http.enqueue(ok("""{"text":"hello"}"""))
        assertEquals("hello", transcribe(service("openai" to "sk-test-123456"), cfg(base = OtConfig(dictionary = listOf("Priya")))).text)
    }

    @Test
    fun theEchoPromptUsesTheProviderBudget() {
        val prompts = mutableListOf<String>()
        core.echoResult = { _, prompt -> prompts += prompt; false }
        val hints = (0 until 400).map { "hint%04d".format(it) }
        http.enqueue(ok("""{"text":"a"}""")).enqueue(ok("""{"text":"a"}""")).enqueue(ok("""{"text":"a"}"""))
        val s = service("groq" to "gsk_abcdef123456", "openai" to "sk-test-123456")
        transcribe(s, cfg("groq", base = OtConfig(dictionary = hints)))
        transcribe(s, cfg("openai", { it.copy(models = mapOf("openai" to "whisper-1")) }, OtConfig(dictionary = hints)))
        transcribe(s, cfg("openai", { it.copy(models = mapOf("openai" to "gpt-4o-mini-transcribe")) }, OtConfig(dictionary = hints)))
        // FakeTextCore.buildSttPrompt = joined hints cut to maxChars
        assertEquals(listOf(890, 900, 3998), prompts.map { it.length })
    }

    @Test
    fun cortiIsExemptFromTheEchoFilter() {
        core.echoResult = { _, _ -> true }
        http.enqueue(ok("""{"access_token":"tok-0123456789"}"""))
            .enqueue(ok("""{"interactionId":"i1"}"""))
            .enqueue(ok("""{"recordingId":"r1"}"""))
            .enqueue(ok("""{"transcripts":[{"text":"Priya"}]}"""))
        val s = service("corti_client_id" to "cid-1", "corti_client_secret" to "csecret-1")
        val t = transcribe(s, cfg("corti", base = OtConfig(dictionary = listOf("Priya"))))
        assertEquals("Priya", t.text)
        assertFalse(core.calls.contains("isPromptEcho"))
        assertFalse(core.calls.contains("buildSttPrompt"))
    }

    // ---- caps / keys -------------------------------------------------------------------------------------------

    @Test
    fun capsGivePayloadTooLargeWithTheExactDetail() {
        // 25 MiB cap: 13_107_200 samples = 26_214_400 bytes + 44 header
        val big = PcmAudio(ShortArray(13_107_200))
        val e = failure(service("openai" to "sk-test-123456"), cfg(), big)
        assertEquals(SttErrorCode.PAYLOAD_TOO_LARGE, e.code)
        assertEquals("This recording is too large for OpenAI.", e.userMessage)
        assertEquals("26214444 bytes exceeds the 26214400 byte limit", e.detail)
        // just under the cap is accepted
        val under = PcmAudio(ShortArray(13_107_200 - 22))
        http.enqueue(ok("""{"text":"fits"}"""))
        assertEquals("fits", transcribe(service("openai" to "sk-test-123456"), cfg(), under).text)
        assertEquals(1, http.requests.size)
    }

    @Test
    fun theGeminiAndOpenRouterCapIs14Mib() {
        val big = PcmAudio(ShortArray(7_340_032)) // 14 MiB of samples + 44
        for ((provider, secret) in listOf("gemini" to "gemini", "openrouter" to "openrouter")) {
            val e = failure(service(secret to "key-12345678"), cfg(provider), big)
            assertEquals(provider, SttErrorCode.PAYLOAD_TOO_LARGE, e.code)
            assertEquals(provider, "14680108 bytes exceeds the 14680064 byte limit", e.detail)
        }
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun aMissingKeyIsNotConfiguredWithTheExactMessageAndNoRequest() {
        val e = failure(service(), cfg())
        assertEquals(SttErrorCode.NOT_CONFIGURED, e.code)
        assertEquals("No API key is set for OpenAI. Add it in Settings.", e.userMessage)
        assertTrue(http.requests.isEmpty())
        assertEquals("No API key is set for xAI. Add it in Settings.", failure(service(), cfg("xai")).userMessage)
        assertEquals("No API key is set for Deepgram. Add it in Settings.", failure(service(), cfg("deepgram")).userMessage)
        assertEquals("No API key is set for Corti. Add it in Settings.", failure(service("corti_client_id" to "cid-1"), cfg("corti")).userMessage)
        assertEquals("No server URL is set for the custom endpoint.", failure(service(), cfg("custom")).userMessage)
    }

    // ---- error handling ----------------------------------------------------------------------------------------

    @Test
    fun httpErrorsKeepTheirCodeAndTheKeyNeverLeaks() {
        val key = "dg3f9a1c77b25e0d84aa6c1e"
        http.enqueue(FakeHttpTransport.json(401, """{"err":"Invalid credentials $key"}"""))
        val e = failure(service("deepgram" to key), cfg("deepgram"))
        assertEquals(SttErrorCode.AUTH_FAILED, e.code)
        assertEquals("Deepgram rejected your API key.", e.userMessage)
        assertFalse(e.detail.contains(key))
        assertFalse(log.entries.any { it.msg.contains(key) })
    }

    @Test
    fun transportFailuresMapToTimeoutAndUnreachable() {
        http.enqueueFailure(timeout = true).enqueueFailure(timeout = false)
        val s = service("openai" to "sk-test-123456")
        assertEquals(SttErrorCode.TIMEOUT, failure(s, cfg()).code)
        assertEquals(SttErrorCode.UNREACHABLE, failure(s, cfg()).code)
    }

    @Test
    fun aProviderThatCrashesBecomesAnOtherErrorWithoutLeakingItsMessage() {
        val crashing = object : com.opentalk.android.api.SttProvider {
            override val id = com.opentalk.android.model.SttProviderId.OPENAI
            override suspend fun transcribe(
                wav: ByteArray,
                opts: com.opentalk.android.model.SttOptions,
                creds: com.opentalk.android.model.SttCredentials,
                cfg: OtConfig,
            ): Transcript = throw IllegalStateException("secret sk-test-123456 in a message")
        }
        val s = DefaultSttService(http, FakeSecretStore(mapOf("openai" to "sk-test-123456")), core, mapOf(crashing.id to crashing))
        val e = failure(s, cfg())
        assertEquals(SttErrorCode.OTHER, e.code)
        assertEquals("OpenAI returned an unexpected error.", e.userMessage)
        assertEquals("IllegalStateException", e.detail)
    }

    @Test
    fun anUnavailableNativeCoreDoesNotBreakTranscription() {
        core.failWith = CoreException("native library is not loaded")
        http.enqueue(ok("""{"text":"works"}"""))
        val t = transcribe(service("openai" to "sk-test-123456"), cfg(base = OtConfig(dictionary = listOf("Priya"))))
        assertEquals("works", t.text)
        // without the registry the configured model (or the provider default) is used
        assertEquals(listOf("gpt-4o-mini-transcribe"), SttTestSupport.texts(http.requests.single(), "model"))
        assertTrue("no hints without the core", SttTestSupport.texts(http.requests.single(), "prompt").isEmpty())
    }

    @Test
    fun noDictatedTextOrKeyReachesTheLog() {
        http.enqueue(ok("""{"text":"my secret dictation sk-test-123456"}"""))
        transcribe(service("openai" to "sk-test-123456"), cfg())
        assertTrue(log.entries.isNotEmpty())
        assertTrue(log.entries.none { it.msg.contains("dictation") || it.msg.contains("sk-test") })
        assertTrue(log.entries.any { it.msg.contains("chars in") })
    }

    // ---- preflight ---------------------------------------------------------------------------------------------

    @Test
    fun preflightReturnsNotConfiguredWhenTheKeyIsMissing() {
        val e = service().preflight(cfg())!!
        assertEquals(SttErrorCode.NOT_CONFIGURED, e.code)
        assertEquals("No API key is set for OpenAI. Add it in Settings.", e.userMessage)
        assertNull(service("openai" to "sk-test-123456").preflight(cfg()))
        assertEquals("No API key is set for Groq. Add it in Settings.", service().preflight(cfg("groq"))!!.userMessage)
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun preflightIsSkippedForTheLocalEngine() {
        assertNull(service().preflight(cfg(configure = { it.copy(engine = "local") })))
    }

    @Test
    fun preflightReportsAProviderWithoutABatchModelAsNotConfigured() {
        val e = service("assemblyai" to "aai-key-12345678").preflight(cfg("assemblyai"))!!
        assertEquals(SttErrorCode.NOT_CONFIGURED, e.code)
        assertEquals("AssemblyAI only supports live transcription, which isn't available in this app. Choose another provider.", e.userMessage)
        // the same through the registry (every model streaming-only)
        core.registriesResult = Registries(
            listOf(
                SttProviderInfo(
                    "gemini", "Gemini", "gemini", "", listOf(SttModelInfo("live", "Live", "", streaming = true, streamingOnly = true)), "live",
                ),
            ),
            emptyList(),
        )
        assertEquals(SttErrorCode.NOT_CONFIGURED, service("gemini" to "key-12345678").preflight(cfg("gemini"))!!.code)
    }

    @Test
    fun preflightChecksTheCustomEndpointAndCortiCredentials() {
        val noUrl = service().preflight(cfg("custom"))!!
        assertEquals(SttErrorCode.NOT_CONFIGURED, noUrl.code)
        assertEquals("No server URL is set for the custom endpoint.", noUrl.userMessage)
        val bad = service().preflight(cfg("custom", { it.copy(customBaseUrl = "http://stt.example.com/v1") }))!!
        assertEquals(SttErrorCode.NOT_CONFIGURED, bad.code)
        assertEquals("The custom transcription endpoint is invalid or unsupported.", bad.userMessage)
        assertNull("a key is optional", service().preflight(cfg("custom", { it.copy(customBaseUrl = "http://localhost:11434/v1") })))
        assertEquals("No API key is set for Corti. Add it in Settings.", service().preflight(cfg("corti"))!!.userMessage)
        assertEquals("No API key is set for Corti. Add it in Settings.", service("corti_client_id" to "cid").preflight(cfg("corti"))!!.userMessage)
        assertNull(service("corti_client_id" to "cid", "corti_client_secret" to "sec").preflight(cfg("corti")))
    }

    // ---- prewarm -----------------------------------------------------------------------------------------------

    @Test
    fun prewarmWarmsTheProvidersOrigin() {
        val s = service()
        s.prewarm(cfg("openai"))
        s.prewarm(cfg("groq"))
        s.prewarm(cfg("xai"))
        s.prewarm(cfg("mistral"))
        s.prewarm(cfg("gemini"))
        s.prewarm(cfg("deepgram"))
        s.prewarm(cfg("tinfoil"))
        s.prewarm(cfg("openrouter"))
        s.prewarm(cfg("corti", { it.copy(cortiEnvironment = "eu") }))
        s.prewarm(cfg("custom", { it.copy(customBaseUrl = "http://localhost:11434/v1/audio/transcriptions") }))
        assertEquals(
            listOf(
                "https://api.openai.com/v1", "https://api.groq.com/openai/v1", "https://api.x.ai/v1", "https://api.mistral.ai/v1",
                "https://generativelanguage.googleapis.com/v1beta", "https://api.deepgram.com/v1", "https://inference.tinfoil.sh/v1",
                "https://openrouter.ai/api/v1", "https://api.eu.corti.app/v2", "http://localhost:11434/v1",
            ),
            http.prewarmed,
        )
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun prewarmSkipsLocalStreamingOnlyAndUnusableEndpoints() {
        val s = service()
        s.prewarm(cfg("openai", { it.copy(engine = "local") }))
        s.prewarm(cfg("assemblyai"))
        s.prewarm(cfg("custom"))
        s.prewarm(cfg("custom", { it.copy(customBaseUrl = "http://stt.example.com") }))
        s.prewarm(cfg("corti", { it.copy(cortiEnvironment = "mars") }))
        assertTrue(http.prewarmed.isEmpty())
    }

    // ---- testSample --------------------------------------------------------------------------------------------

    @Test
    fun testSampleDecodesTheBundledWavAndRunsTheFullDispatch() {
        http.enqueue(ok("""{"text":"Hey, can you send the quarterly report?"}"""))
        val sample = java.io.File(Fixtures.testdataDir(), "../app/src/main/assets/sample_tts.wav").readBytes()
        val t = runBlocking { service("openai" to "sk-test-123456").testSample(cfg(), sample) }
        assertEquals("Hey, can you send the quarterly report?", t.text)
        val sent = (http.requests.single().body as HttpBody.Multipart).parts.filterIsInstance<HttpBody.Multipart.Part.File>().single().bytes
        assertEquals(sample.size - 2, sent.size) // 46-byte desktop header becomes the canonical 44
        assertEquals("RIFF", String(sent, 0, 4))
    }

    @Test
    fun testSampleRejectsAnUnreadableSample() {
        val e = try {
            runBlocking { service("openai" to "sk-test-123456").testSample(cfg(), ByteArray(10)) }
            throw AssertionError("expected failure")
        } catch (e: SttException) {
            e
        }
        assertEquals(SttErrorCode.OTHER, e.code)
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun theDefaultProvidersCoverEveryBatchRowAndNotAssemblyAi() {
        val ids = DefaultSttService.defaultProviders(http).keys
        assertEquals(com.opentalk.android.model.SttProviderId.entries.toSet() - com.opentalk.android.model.SttProviderId.ASSEMBLYAI, ids)
    }

    @Suppress("unused")
    private val unused: HttpResponse? = null
}
