package com.opentalk.android.stt.providers

import com.opentalk.android.api.HttpBody
import com.opentalk.android.api.HttpResponse
import com.opentalk.android.api.HttpTransport
import com.opentalk.android.model.SttOptions
import com.opentalk.android.model.SttProviderId
import com.opentalk.android.model.Transcript
import com.opentalk.android.stt.SttErrors
import com.opentalk.android.stt.SttLimits
import com.opentalk.android.stt.SttPrompt
import com.opentalk.android.stt.SttSupport
import com.opentalk.android.stt.asObject
import com.opentalk.android.stt.asString
import com.opentalk.android.stt.get
import java.util.Locale
import kotlinx.serialization.json.Json

/**
 * Shared multipart engine of the OpenAI-compatible providers: OpenAI, Groq, Tinfoil and Custom / Azure (Package 2).
 * Port of `transcribe_multipart` in desktop `stt/providers/openai.rs`, minus `stream` (Android parses JSON only).
 */
class OpenAiCompatEngine(private val http: HttpTransport) {
    /** How the key travels. */
    sealed interface Auth {
        class Bearer(val key: String) : Auth
        class ApiKey(val key: String) : Auth
        data object None : Auth
    }

    /** One OpenAI-shaped multipart transcription call. */
    class Request(
        val provider: SttProviderId,
        /** Provider name for error messages. */
        val name: String,
        val selfHosted: Boolean,
        val url: String,
        val auth: Auth,
        val model: String,
        val promptLimit: Int,
        /** Send the dictionary as `keywords[]` (gpt-transcribe) with overflow in `prompt`. */
        val keywords: Boolean,
    )

    suspend fun transcribe(wav: ByteArray, opts: SttOptions, req: Request): Transcript {
        SttSupport.checkSize(req.name, req.selfHosted, wav.size, SttLimits.BYOK_FILE_LIMIT)
        val parts = mutableListOf<HttpBody.Multipart.Part>()
        parts += HttpBody.Multipart.Part.File("file", "audio.wav", "audio/wav", wav)
        parts += HttpBody.Multipart.Part.Text("model", req.model)
        SttPrompt.languageOrNull(opts.language)?.let { parts += HttpBody.Multipart.Part.Text("language", SttPrompt.baseLang(it)) }

        val keywords: List<String>
        val prompt: String
        if (req.keywords) {
            val terms = SttPrompt.splitTerms(opts.hints)
            keywords = terms.take(MAX_KEYWORDS)
            prompt = SttPrompt.trimPrompt(terms.drop(MAX_KEYWORDS).joinToString(", "), req.promptLimit)
        } else {
            keywords = emptyList()
            prompt = SttPrompt.joinPrompt(opts.hints, req.promptLimit)
        }
        if (prompt.isNotEmpty()) parts += HttpBody.Multipart.Part.Text("prompt", prompt)
        keywords.forEach { parts += HttpBody.Multipart.Part.Text("keywords[]", it) }

        val headers = when (val a = req.auth) {
            is Auth.Bearer -> mapOf("Authorization" to "Bearer ${a.key}")
            is Auth.ApiKey -> mapOf("api-key" to a.key)
            Auth.None -> emptyMap()
        }
        val secrets = when (val a = req.auth) {
            is Auth.Bearer -> listOf(a.key)
            is Auth.ApiKey -> listOf(a.key)
            Auth.None -> emptyList()
        }
        val resp = SttSupport.send(
            http,
            SttSupport.post(req.url, headers, HttpBody.Multipart(parts), SttSupport.timeoutMs(opts)),
            req.name, req.model, req.selfHosted, secrets,
        )
        if (isEventStream(resp)) {
            return Transcript(parseSse(resp.text), null, req.provider.wire, req.model)
        }
        return textJson(resp, req)
    }

    private fun textJson(resp: HttpResponse, req: Request): Transcript {
        val json = SttSupport.parseJson(resp.text, req.name, req.selfHosted)
        val text = json["text"].asString() ?: throw SttErrors.badResponse(req.name, req.selfHosted, "no `text` field", SttSupport.shape(json))
        val language = json["language"].asString()?.trim()?.takeIf { it.isNotEmpty() }
        return Transcript(text, language, req.provider.wire, req.model)
    }

    companion object {
        /** OpenAI rejects forms with more than ~1,000 parts; the rest ride in `prompt`. */
        const val MAX_KEYWORDS = 900

        /** A reply that is an SSE stream although `stream` was not requested. */
        fun isEventStream(resp: HttpResponse): Boolean =
            resp.headers["content-type"]?.lowercase(Locale.ROOT)?.contains("text/event-stream") == true ||
                resp.text.trimStart().startsWith("data:")

        /**
         * Assembles the transcript from an OpenAI transcription event stream: `transcript.text.delta` appends `delta`,
         * `transcript.text.segment` appends `text`, `transcript.text.done` wins with its full `text`, `[DONE]` finalises.
         */
        fun parseSse(body: String): String {
            val collected = StringBuilder()
            var done: String? = null
            for (raw in body.lineSequence()) {
                val line = raw.trim()
                if (!line.startsWith("data:")) continue
                val data = line.removePrefix("data:").trim()
                if (data == "[DONE]") {
                    if (done == null) done = collected.toString()
                    continue
                }
                val ev = try {
                    Json.parseToJsonElement(data).asObject() ?: continue
                } catch (e: kotlinx.serialization.SerializationException) {
                    continue
                } catch (e: IllegalArgumentException) {
                    continue
                }
                when (ev["type"].asString()) {
                    "transcript.text.delta" -> collected.append(ev["delta"].asString().orEmpty())
                    "transcript.text.segment" -> collected.append(ev["text"].asString().orEmpty())
                    "transcript.text.done" -> ev["text"].asString()?.let { done = it }
                }
            }
            return done ?: collected.toString()
        }
    }
}
