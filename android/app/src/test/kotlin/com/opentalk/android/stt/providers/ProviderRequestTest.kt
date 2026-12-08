package com.opentalk.android.stt.providers

import com.opentalk.android.api.HttpBody
import com.opentalk.android.api.HttpRequest
import com.opentalk.android.api.SttProvider
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.SttConfig
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import com.opentalk.android.stt.SttTestSupport
import com.opentalk.android.stt.SttTestSupport.creds
import com.opentalk.android.stt.SttTestSupport.opts
import com.opentalk.android.testing.FakeHttpTransport
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exact URL / header / body assertions for every row of PLAN 10.2 (golden strings). */
class ProviderRequestTest {
    private val wav = SttTestSupport.wav
    private val cfg = OtConfig()

    private fun ok(body: String) = FakeHttpTransport.json(200, body)

    private fun names(r: HttpRequest) = SttTestSupport.names(r)
    private fun texts(r: HttpRequest, n: String) = SttTestSupport.texts(r, n)

    private fun assertFile(req: HttpRequest) {
        val f = SttTestSupport.file(req)
        assertEquals("file", f.name)
        assertEquals("audio.wav", f.filename)
        assertEquals("audio/wav", f.contentType)
        assertArrayEquals(wav, f.bytes)
    }

    private fun failure(block: suspend () -> Unit): SttException? = try {
        runBlocking { block() }
        null
    } catch (e: SttException) {
        e
    }

    // ---- OpenAI -----------------------------------------------------------------------------------------------

    @Test
    fun openAiRequestShape() {
        val http = FakeHttpTransport().enqueue(ok("""{"text":" Hello there."}"""))
        val t = runBlocking {
            OpenAiProvider(http).transcribe(wav, opts("whisper-1", "en-US", listOf("Priya", "OpenTalk")), creds("sk-test-123456"), cfg)
        }
        assertEquals(" Hello there.", t.text)
        assertEquals("openai", t.provider)
        assertEquals("whisper-1", t.model)
        val r = http.requests.single()
        assertEquals("POST", r.method)
        assertEquals("https://api.openai.com/v1/audio/transcriptions", r.url)
        assertEquals(mapOf("Authorization" to "Bearer sk-test-123456"), r.headers)
        assertEquals(30_000L, r.timeoutMs)
        assertEquals(listOf("file", "model", "language", "prompt"), names(r))
        assertFile(r)
        assertEquals(listOf("whisper-1"), texts(r, "model"))
        assertEquals(listOf("en"), texts(r, "language"))
        assertEquals(listOf("Priya, OpenTalk"), texts(r, "prompt"))
        assertTrue("stream is never sent", texts(r, "stream").isEmpty())
        assertTrue(texts(r, "keywords[]").isEmpty())
    }

    @Test
    fun openAiAutoLanguageAndNoHintsOmitTheFields() {
        val http = FakeHttpTransport().enqueue(ok("""{"text":"x"}"""))
        runBlocking { OpenAiProvider(http).transcribe(wav, opts("whisper-1", null), creds(), cfg) }
        assertEquals(listOf("file", "model"), names(http.requests.single()))
    }

    @Test
    fun openAiBlankModelFallsBackToTheDefault() {
        val http = FakeHttpTransport().enqueue(ok("""{"text":"x"}"""))
        val t = runBlocking { OpenAiProvider(http).transcribe(wav, opts(" "), creds(), cfg) }
        assertEquals("gpt-4o-mini-transcribe", t.model)
        assertEquals(listOf("gpt-4o-mini-transcribe"), texts(http.requests.single(), "model"))
    }

    @Test
    fun openAiTranscribeModelsGetTheLargerPromptBudgetAndNoKeywords() {
        val http = FakeHttpTransport().enqueue(ok("""{"text":"x"}"""))
        val hints = (0 until 2000).map { "word$it" }
        runBlocking { OpenAiProvider(http).transcribe(wav, opts("gpt-4o-transcribe", null, hints), creds(), cfg) }
        val prompt = texts(http.requests.single(), "prompt").single()
        assertTrue(prompt.length <= 8000)
        assertTrue(prompt.length > 7900)
        assertTrue("cut at a comma, never mid-word", prompt.substringAfterLast(", ").matches(Regex("word\\d+")))
        assertTrue(texts(http.requests.single(), "keywords[]").isEmpty())
    }

    @Test
    fun gptTranscribeSendsKeywordsAndPutsTheOverflowInThePrompt() {
        val http = FakeHttpTransport().enqueue(ok("""{"text":"x"}"""))
        val hints = (0 until 950).map { "t$it" } + listOf("a,b")
        runBlocking { OpenAiProvider(http).transcribe(wav, opts("gpt-transcribe", "de", hints), creds(), cfg) }
        val r = http.requests.single()
        val kw = texts(r, "keywords[]")
        assertEquals(900, kw.size)
        assertEquals("t0", kw.first())
        assertEquals("t899", kw.last())
        // overflow = t900..t949, then "a", "b" in order, joined with ", "
        assertEquals((900 until 950).joinToString(", ") { "t$it" } + ", a, b", texts(r, "prompt").single())
        assertEquals(listOf("file", "model", "language", "prompt") + List(900) { "keywords[]" }, names(r))
    }

    @Test
    fun gptTranscribeWithFewHintsSendsOnlyKeywords() {
        val http = FakeHttpTransport().enqueue(ok("""{"text":"x"}"""))
        runBlocking { OpenAiProvider(http).transcribe(wav, opts("gpt-transcribe", null, listOf("Priya", "Zoë, Kim")), creds(), cfg) }
        val r = http.requests.single()
        assertEquals(listOf("file", "model", "keywords[]", "keywords[]", "keywords[]"), names(r))
        assertEquals(listOf("Priya", "Zoë", "Kim"), texts(r, "keywords[]"))
    }

    // ---- Groq -------------------------------------------------------------------------------------------------

    @Test
    fun groqRequestShape() {
        val http = FakeHttpTransport().enqueue(ok("""{"text":" hi","language":"english"}"""))
        val hints = (0 until 400).map { "hint%04d".format(it) } // 10 chars per entry with the separator
        val t = runBlocking { GroqProvider(http).transcribe(wav, opts("whisper-large-v3", "de", hints), creds("gsk_abcdef123456"), cfg) }
        assertEquals(" hi", t.text)
        assertEquals("english", t.detectedLanguage)
        assertEquals("groq", t.provider)
        val r = http.requests.single()
        assertEquals("https://api.groq.com/openai/v1/audio/transcriptions", r.url)
        assertEquals(mapOf("Authorization" to "Bearer gsk_abcdef123456"), r.headers)
        assertEquals(listOf("file", "model", "language", "prompt"), names(r))
        assertEquals(listOf("whisper-large-v3"), texts(r, "model"))
        val prompt = texts(r, "prompt").single()
        assertEquals("Groq prompt limit is 890, cut at the last comma", 888, prompt.length)
        assertTrue(texts(r, "keywords[]").isEmpty())
    }

    @Test
    fun groqDefaultModel() {
        val http = FakeHttpTransport().enqueue(ok("""{"text":"x"}"""))
        runBlocking { GroqProvider(http).transcribe(wav, opts(""), creds(), cfg) }
        assertEquals(listOf("whisper-large-v3-turbo"), texts(http.requests.single(), "model"))
    }

    // ---- xAI --------------------------------------------------------------------------------------------------

    @Test
    fun xaiRequestShapeWithASupportedLanguage() {
        val http = FakeHttpTransport().enqueue(ok("""{"text":"Hello world.","language":"en","duration":1.0}"""))
        val hints = listOf(" Priya ", "", "x".repeat(80)) + (1..120).map { "term$it" }
        val t = runBlocking { XaiProvider(http).transcribe(wav, opts("ignored", "en-GB", hints), creds("xai-test-123456"), cfg) }
        assertEquals("Hello world.", t.text)
        val r = http.requests.single()
        assertEquals("POST", r.method)
        assertEquals("https://api.x.ai/v1/stt", r.url)
        assertEquals(mapOf("Authorization" to "Bearer xai-test-123456"), r.headers)
        val names = names(r)
        assertEquals(listOf("file", "language", "format") + List(100) { "keyterm" }, names)
        assertFalse("xAI takes no model", "model" in names)
        assertEquals(listOf("en"), texts(r, "language"))
        assertEquals(listOf("true"), texts(r, "format"))
        val terms = texts(r, "keyterm")
        assertEquals("Priya", terms[0])
        assertEquals("x".repeat(50), terms[1])
        assertEquals("term98", terms[99])
        assertFile(r)
    }

    @Test
    fun xaiOmitsLanguageAndFormatForUnsupportedOrAutoLanguages() {
        for (lang in listOf("xx", "auto", null, "")) {
            val http = FakeHttpTransport().enqueue(ok("""{"text":"x"}"""))
            runBlocking { XaiProvider(http).transcribe(wav, opts("m", lang), creds(), cfg) }
            assertEquals("lang=$lang", listOf("file"), names(http.requests.single()))
        }
    }

    // ---- Mistral ----------------------------------------------------------------------------------------------

    @Test
    fun mistralRequestShapeUsesXApiKeyNotBearer() {
        val http = FakeHttpTransport().enqueue(ok("""{"text":"Bonjour."}"""))
        val hints = listOf("Priya Shah, OpenTalk", "Zoë") + (1..120).map { "w$it" }
        val t = runBlocking {
            MistralProvider(http).transcribe(wav, opts("voxtral-mini-latest", "fr-FR", hints), creds("mistral-test-key-123"), cfg)
        }
        assertEquals("Bonjour.", t.text)
        val r = http.requests.single()
        assertEquals("https://api.mistral.ai/v1/audio/transcriptions", r.url)
        assertEquals(mapOf("x-api-key" to "mistral-test-key-123"), r.headers)
        assertEquals(listOf("file", "model", "language") + List(100) { "context_bias" }, names(r))
        assertEquals(listOf("voxtral-mini-latest"), texts(r, "model"))
        assertEquals(listOf("fr"), texts(r, "language"))
        assertEquals(listOf("Priya", "Shah", "OpenTalk", "Zoë", "w1"), texts(r, "context_bias").take(5))
        assertEquals(100, texts(r, "context_bias").size)
    }

    @Test
    fun mistralDefaultModel() {
        val http = FakeHttpTransport().enqueue(ok("""{"text":"x"}"""))
        runBlocking { MistralProvider(http).transcribe(wav, opts(""), creds(), cfg) }
        assertEquals(listOf("voxtral-mini-latest"), texts(http.requests.single(), "model"))
    }

    // ---- Gemini -----------------------------------------------------------------------------------------------

    @Test
    fun geminiRequestBodyIsExact() {
        val http = FakeHttpTransport().enqueue(ok("""{"status":"completed","output_text":"Hello there."}"""))
        val t = runBlocking {
            GeminiProvider(http).transcribe(
                wav, opts("gemini-3.5-transcribe", "en-US", listOf(" Priya ", "", "OpenTalk")), creds("AIzaSy-test-key"), cfg,
            )
        }
        assertEquals("Hello there.", t.text)
        val r = http.requests.single()
        assertEquals("POST", r.method)
        assertEquals("https://generativelanguage.googleapis.com/v1beta/interactions", r.url)
        assertEquals(mapOf("x-goog-api-key" to "AIzaSy-test-key"), r.headers)
        assertEquals("application/json", (r.body as HttpBody.Bytes).contentType)
        val b64 = Base64.getEncoder().encodeToString(wav)
        assertEquals(
            """{"model":"gemini-3.5-transcribe","input":[{"type":"audio","data":"$b64","mime_type":"audio/wav"}],""" +
                """"generation_config":{"transcription_config":{"language_codes":["en"],"custom_vocabulary":["Priya","OpenTalk"]}}}""",
            SttTestSupport.jsonBody(r),
        )
    }

    @Test
    fun geminiOmitsGenerationConfigWithoutLanguageAndVocabulary() {
        val http = FakeHttpTransport().enqueue(ok("""{"output_text":"x"}"""))
        runBlocking { GeminiProvider(http).transcribe(wav, opts("gemini-3.5-transcribe", null, listOf(" ", "")), creds(), cfg) }
        val body = Json.parseToJsonElement(SttTestSupport.jsonBody(http.requests.single())).jsonObject
        assertEquals(listOf("model", "input"), body.keys.toList())
    }

    @Test
    fun geminiLanguageOnlyAndVocabularyOnly() {
        val http = FakeHttpTransport().enqueue(ok("""{"output_text":"x"}""")).enqueue(ok("""{"output_text":"x"}"""))
        runBlocking {
            GeminiProvider(http).transcribe(wav, opts("gemini-3.5-transcribe", "de"), creds(), cfg)
            GeminiProvider(http).transcribe(wav, opts("gemini-3.5-transcribe", null, listOf("Zoë")), creds(), cfg)
        }
        fun config(i: Int) = Json.parseToJsonElement(SttTestSupport.jsonBody(http.requests[i])).jsonObject["generation_config"]!!
            .jsonObject["transcription_config"]!!.jsonObject
        assertEquals(listOf("language_codes"), config(0).keys.toList())
        assertEquals(listOf("custom_vocabulary"), config(1).keys.toList())
    }

    // ---- Deepgram ---------------------------------------------------------------------------------------------

    @Test
    fun deepgramRequestIsExact() {
        val http = FakeHttpTransport().enqueue(ok(DEEPGRAM_OK))
        val t = runBlocking {
            DeepgramProvider(http).transcribe(wav, opts("nova-3", "en-US", listOf("Priya Shah", "Open&Talk")), creds("dg-key-12345"), cfg)
        }
        assertEquals("Hello there.", t.text)
        assertEquals("en", t.detectedLanguage)
        val r = http.requests.single()
        assertEquals("POST", r.method)
        assertEquals(
            "https://api.deepgram.com/v1/listen?model=nova-3&smart_format=true&punctuate=true&language=en-US&keyterm=Priya%20Shah&keyterm=Open%26Talk",
            r.url,
        )
        assertEquals(mapOf("Authorization" to "Token dg-key-12345"), r.headers)
        val body = r.body as HttpBody.Bytes
        assertEquals("audio/wav", body.contentType)
        assertArrayEquals(wav, body.bytes)
    }

    @Test
    fun deepgramOlderModelsUseKeywordsAndAutoLanguageIsOmitted() {
        val http = FakeHttpTransport().enqueue(ok(DEEPGRAM_OK))
        runBlocking { DeepgramProvider(http).transcribe(wav, opts("nova-2", "auto", listOf("x".repeat(60), "")), creds(), cfg) }
        assertEquals(
            "https://api.deepgram.com/v1/listen?model=nova-2&smart_format=true&punctuate=true&keywords=${"x".repeat(50)}",
            http.requests.single().url,
        )
    }

    @Test
    fun deepgramCapsKeytermsAt100() {
        val http = FakeHttpTransport().enqueue(ok(DEEPGRAM_OK))
        runBlocking { DeepgramProvider(http).transcribe(wav, opts("nova-3", null, (1..150).map { "t$it" }), creds(), cfg) }
        assertEquals(100, Regex("keyterm=").findAll(http.requests.single().url).count())
    }

    // ---- Tinfoil ----------------------------------------------------------------------------------------------

    @Test
    fun tinfoilRequestShape() {
        val http = FakeHttpTransport().enqueue(ok("""{"text":"seven"}"""))
        val t = runBlocking { TinfoilProvider(http).transcribe(wav, opts("", "en", listOf("Priya")), creds("tf-key-12345"), cfg) }
        assertEquals("seven", t.text)
        assertEquals("voxtral-small-24b", t.model)
        val r = http.requests.single()
        assertEquals("https://inference.tinfoil.sh/v1/audio/transcriptions", r.url)
        assertEquals(mapOf("Authorization" to "Bearer tf-key-12345"), r.headers)
        assertEquals(listOf("file", "model", "language", "prompt"), names(r))
        assertEquals(listOf("voxtral-small-24b"), texts(r, "model"))
        assertTrue(texts(r, "stream").isEmpty())
    }

    // ---- OpenRouter -------------------------------------------------------------------------------------------

    @Test
    fun openRouterRequestBodyIsExact() {
        val http = FakeHttpTransport().enqueue(ok("""{"choices":[{"message":{"content":"Hey, can you send the report?"}}]}"""))
        val t = runBlocking {
            OpenRouterProvider(http).transcribe(
                wav, opts("thinkingmachines/inkling-small:free", "en-US", listOf("Priya", "OpenTalk")), creds("sk-or-v1-test-key-0001"), cfg,
            )
        }
        assertEquals("Hey, can you send the report?", t.text)
        val r = http.requests.single()
        assertEquals("POST", r.method)
        assertEquals("https://openrouter.ai/api/v1/chat/completions", r.url)
        assertEquals(
            mapOf(
                "Authorization" to "Bearer sk-or-v1-test-key-0001",
                "HTTP-Referer" to "https://github.com/ErsatzHitman/opentalk",
                "X-Title" to "OpenTalk",
            ),
            r.headers,
        )
        assertEquals("application/json", (r.body as HttpBody.Bytes).contentType)
        val b64 = Base64.getEncoder().encodeToString(wav)
        val system = "You are a verbatim speech-to-text engine. Transcribe the audio exactly as spoken, in the language spoken; never translate. " +
            "Reply with the transcript text only: no preamble, no quotation marks, no markdown, no timestamps, no speaker labels, no commentary. " +
            "Use natural punctuation and capitalisation. If there is no intelligible speech, reply with nothing." +
            " The speaker is speaking the language with ISO 639-1 code \"en\"." +
            " Spell these names and terms exactly as written when they are spoken: Priya, OpenTalk."
        val expected = buildJsonObject {
            put("model", "thinkingmachines/inkling-small:free")
            put("temperature", 0)
            put(
                "messages",
                buildJsonArray {
                    add(buildJsonObject { put("role", "system"); put("content", system) })
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put(
                                "content",
                                buildJsonArray {
                                    add(buildJsonObject { put("type", "text"); put("text", "Transcribe this audio.") })
                                    add(
                                        buildJsonObject {
                                            put("type", "input_audio")
                                            put("input_audio", buildJsonObject { put("data", b64); put("format", "wav") })
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
        }
        assertEquals(expected.toString(), SttTestSupport.jsonBody(r))
        assertTrue(
            SttTestSupport.jsonBody(r).startsWith(
                """{"model":"thinkingmachines/inkling-small:free","temperature":0,"messages":[{"role":"system","content":"You are a verbatim""",
            ),
        )
    }

    @Test
    fun openRouterSystemPromptWithoutLanguageOrHintsIsPlain() {
        val p = OpenRouterProvider.systemPrompt(opts("m"))
        assertFalse(p.contains("ISO 639-1"))
        assertFalse(p.contains("Spell these"))
        assertTrue(p.endsWith("reply with nothing."))
    }

    @Test
    fun openRouterVocabularyIsCappedAt4000Chars() {
        val p = OpenRouterProvider.systemPrompt(opts("m", null, (0 until 2000).map { "word$it" }))
        val vocab = p.substringAfter("written when they are spoken: ").removeSuffix(".")
        assertTrue(vocab.length <= 4000)
        assertTrue(vocab.length > 3900)
    }

    // ---- Custom / Azure ---------------------------------------------------------------------------------------

    private fun custom(base: String, model: String = "my-whisper") = OtConfig(stt = SttConfig(customBaseUrl = base, customModel = model))

    private fun customCall(
        base: String,
        key: String?,
        model: String = "my-whisper",
        lang: String? = "en",
        hints: List<String> = listOf("Priya"),
    ): HttpRequest {
        val http = FakeHttpTransport().enqueue(ok("""{"text":"x"}"""))
        runBlocking { CustomProvider(http).transcribe(wav, opts(model, lang, hints), creds(key), custom(base, model)) }
        return http.requests.single()
    }

    @Test
    fun customPlainEndpointUsesBearerOnlyWhenAKeyExists() {
        val withKey = customCall("https://api.example.com/v1/", "ck-12345678")
        assertEquals("https://api.example.com/v1/audio/transcriptions", withKey.url)
        assertEquals(mapOf("Authorization" to "Bearer ck-12345678"), withKey.headers)
        assertEquals(listOf("file", "model", "language", "prompt"), names(withKey))
        assertEquals(listOf("my-whisper"), texts(withKey, "model"))
        assertTrue(customCall("https://api.example.com/v1", null).headers.isEmpty())
        assertTrue(customCall("https://api.example.com", "  ").headers.isEmpty())
    }

    @Test
    fun customEndpointResolution() {
        fun url(base: String) = customCall(base, null).url
        assertEquals("https://api.example.com/v1/audio/transcriptions", url("https://api.example.com/v1/audio/transcriptions"))
        assertEquals("https://api.example.com/v1/audio/transcriptions", url("https://api.example.com/v1/chat/completions"))
        assertEquals("https://api.example.com/audio/transcriptions", url("https://api.example.com/audio/transcriptions/"))
        assertEquals("https://api.example.com/v1/audio/transcriptions", url("https://api.example.com/V1/Models"))
        assertEquals("https://api.example.com/audio/transcriptions", url("https://api.example.com/responses"))
        assertEquals("https://api.example.com/v1/audio/transcriptions?x=1#h", url("https://api.example.com/v1/models?x=1#h"))
        assertEquals("https://stt.example.com/audio/transcriptions", url("stt.example.com")) // https:// is added
        assertEquals("http://localhost:8080/v1/audio/transcriptions", url("http://localhost:8080/v1"))
        assertEquals("http://192.168.1.20:9000/audio/transcriptions", url("http://192.168.1.20:9000"))
        assertEquals("http://box.ts.net/v1/audio/transcriptions", url("http://box.ts.net/v1"))
    }

    @Test
    fun customBlankUrlIsNotConfiguredAndInsecureUrlIsOther() {
        val http = FakeHttpTransport()
        fun fail(base: String) = failure { CustomProvider(http).transcribe(wav, opts("m"), creds(null), custom(base)) }!!
        val blank = fail("  ")
        assertEquals(SttErrorCode.NOT_CONFIGURED, blank.code)
        assertEquals("No server URL is set for the custom endpoint.", blank.userMessage)
        for (bad in listOf("http://stt.example.com/v1", "ftp://x.example.com", "http://8.8.8.8/v1")) {
            val e = fail(bad)
            assertEquals(bad, SttErrorCode.OTHER, e.code)
            assertEquals("The custom transcription endpoint is invalid or unsupported.", e.userMessage)
        }
        assertTrue("no request is sent", http.requests.isEmpty())
    }

    @Test
    fun customGroqUrlUsesThe890PromptLimit() {
        val hints = (0 until 400).map { "hint%04d".format(it) }
        val r = customCall("https://api.groq.com/openai/v1", "gsk_abcdef123456", model = "whisper-large-v3", hints = hints)
        assertEquals("https://api.groq.com/openai/v1/audio/transcriptions", r.url)
        assertEquals(888, texts(r, "prompt").single().length)
        val other = customCall("https://api.example.com/v1", null, model = "whisper-1", hints = hints)
        assertEquals(898, texts(other, "prompt").single().length)
    }

    @Test
    fun azureEndpointRoutesByDeploymentAndUsesApiKeyHeader() {
        val r = customCall("https://contoso.openai.azure.com/", "az-key-12345", model = "my whisper")
        assertEquals("https://contoso.openai.azure.com/openai/deployments/my%20whisper/audio/transcriptions?api-version=2024-10-21", r.url)
        assertEquals(mapOf("api-key" to "az-key-12345"), r.headers)
        assertEquals(listOf("file", "model", "language", "prompt"), names(r))
    }

    @Test
    fun azureKeepsTheUsersApiVersionAndCompleteUrls() {
        assertEquals(
            "https://x.cognitiveservices.azure.com/openai/deployments/dep/audio/transcriptions?api-version=2025-04-01-preview",
            customCall("https://x.cognitiveservices.azure.com/?api-version=2025-04-01-preview", "k-12345678", model = "dep").url,
        )
        assertEquals(
            "https://x.services.ai.azure.com/openai/deployments/dep/audio/transcriptions?api-version=2024-10-21",
            customCall("https://x.services.ai.azure.com", "k-12345678", model = "dep").url,
        )
        // a URL that already ends in /audio/transcriptions is kept as typed (minus #hash)
        assertEquals(
            "https://x.openai.azure.com/openai/deployments/d1/audio/transcriptions?api-version=2024-02-01",
            customCall(
                "https://x.openai.azure.com/openai/deployments/d1/audio/transcriptions?api-version=2024-02-01#frag", "k-12345678", model = "dep",
            ).url,
        )
    }

    @Test
    fun customNormalizeBaseUrlTable() {
        val table = listOf(
            "https://api.example.com/v1/audio/transcriptions" to "https://api.example.com/v1",
            "https://api.example.com/audio/transcriptions/" to "https://api.example.com",
            "https://api.example.com/v1/chat/completions" to "https://api.example.com/v1",
            "https://api.example.com/v1/" to "https://api.example.com/v1",
            "https://api.example.com/V1/Models" to "https://api.example.com/v1",
            "https://api.example.com/v1/audio/translations" to "https://api.example.com/v1",
            "https://x.openai.azure.com/openai/v1/audio/transcriptions?api-version=2024-10-21" to
                "https://x.openai.azure.com/openai/v1?api-version=2024-10-21",
            "  " to "",
        )
        for ((input, want) in table) assertEquals(input, want, CustomProvider.normalizeBaseUrl(input))
    }

    @Test
    fun customPrewarmUrl() {
        assertEquals("https://contoso.openai.azure.com", CustomProvider.prewarmUrl("contoso.openai.azure.com/"))
        assertEquals("http://127.0.0.1:8080/v1", CustomProvider.prewarmUrl("http://127.0.0.1:8080/v1/audio/transcriptions"))
        assertNull(CustomProvider.prewarmUrl("http://stt.example.com/v1"))
        assertNull(CustomProvider.prewarmUrl("  "))
    }

    // ---- caps and keys (provider level) -----------------------------------------------------------------------

    @Test
    fun everyProviderRejectsAnOversizedRecordingBeforeTheNetwork() {
        val mib = 1024 * 1024
        val over25 = ByteArray(25 * mib + 1)
        val over14 = ByteArray(14 * mib + 1)
        val http = FakeHttpTransport()
        val c = custom("https://api.example.com/v1")
        val cases: List<Triple<String, SttProvider, ByteArray>> = listOf(
            Triple("OpenAI", OpenAiProvider(http), over25),
            Triple("Groq", GroqProvider(http), over25),
            Triple("xAI", XaiProvider(http), over25),
            Triple("Mistral", MistralProvider(http), over25),
            Triple("Deepgram", DeepgramProvider(http), over25),
            Triple("Tinfoil", TinfoilProvider(http), over25),
            Triple("Gemini", GeminiProvider(http), over14),
            Triple("OpenRouter", OpenRouterProvider(http), over14),
            Triple("Your server", CustomProvider(http), over25),
            Triple("Corti", CortiProvider(http), over25),
        )
        for ((name, provider, bytes) in cases) {
            val cap = if (bytes === over14) 14 * mib else 25 * mib
            val e = failure { provider.transcribe(bytes, opts("m"), creds("key-12345678", mapOf("client_secret" to "secret-12345")), c) }!!
            assertEquals(name, SttErrorCode.PAYLOAD_TOO_LARGE, e.code)
            assertEquals(name, "${bytes.size} bytes exceeds the $cap byte limit", e.detail)
        }
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun everyKeyedProviderRequiresAKey() {
        val http = FakeHttpTransport()
        val c = custom("https://api.example.com/v1")
        val named = listOf(
            "OpenAI" to OpenAiProvider(http), "Groq" to GroqProvider(http), "xAI" to XaiProvider(http), "Mistral" to MistralProvider(http),
            "Gemini" to GeminiProvider(http), "Deepgram" to DeepgramProvider(http), "Tinfoil" to TinfoilProvider(http),
            "OpenRouter" to OpenRouterProvider(http), "Corti" to CortiProvider(http),
        )
        for ((name, provider) in named) {
            for (key in listOf(null, "", "   ")) {
                val e = failure { provider.transcribe(wav, opts("m"), creds(key), c) }!!
                assertEquals(name, SttErrorCode.NOT_CONFIGURED, e.code)
                assertEquals("No API key is set for $name. Add it in Settings.", e.userMessage)
            }
        }
        assertTrue(http.requests.isEmpty())
    }

    private companion object {
        const val DEEPGRAM_OK =
            """{"metadata":{},"results":{"channels":[{"detected_language":"en","alternatives":[{"transcript":"Hello there.","confidence":0.99}]}]}}"""
    }
}
