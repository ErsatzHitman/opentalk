package com.opentalk.android.stt.providers

import com.opentalk.android.api.HttpTransport
import com.opentalk.android.api.SttProvider
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.SttCredentials
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import com.opentalk.android.model.SttOptions
import com.opentalk.android.model.SttProviderId
import com.opentalk.android.model.Transcript
import com.opentalk.android.stt.SttErrors
import com.opentalk.android.stt.SttPrompt
import com.opentalk.android.stt.SttSupport
import com.opentalk.android.util.UrlPolicy
import java.util.Locale

/**
 * Custom OpenAI-compatible endpoint (self-hosted servers, gateways, Azure OpenAI), port of `stt/providers/custom.rs`.
 * The base URL comes from `cfg.stt.customBaseUrl`, is normalised (API-path suffixes stripped, `?query` / `#hash` kept
 * aside) and must pass [UrlPolicy]. Azure hosts route by deployment (the model name) and authenticate with `api-key`.
 */
class CustomProvider(http: HttpTransport) : SttProvider {
    override val id: SttProviderId = SttProviderId.CUSTOM
    private val engine = OpenAiCompatEngine(http)

    override suspend fun transcribe(wav: ByteArray, opts: SttOptions, creds: SttCredentials, cfg: OtConfig): Transcript {
        val model = SttSupport.modelOr(opts, DEFAULT_MODEL)
        val endpoint = resolveEndpoint(cfg.stt.customBaseUrl, model)
        val key = creds.apiKey?.trim()?.takeIf { it.isNotEmpty() }
        val auth = when {
            key == null -> OpenAiCompatEngine.Auth.None
            endpoint.azure -> OpenAiCompatEngine.Auth.ApiKey(key)
            else -> OpenAiCompatEngine.Auth.Bearer(key)
        }
        return engine.transcribe(
            wav, opts,
            OpenAiCompatEngine.Request(
                provider = id, name = SttErrors.SELF_HOSTED_NAME, selfHosted = true, url = endpoint.url, auth = auth, model = model,
                promptLimit = SttPrompt.promptLimit(endpoint.url.contains("api.groq.com"), model), keywords = false,
            ),
        )
    }

    /** Transcription URL for the configured base, and whether it is an Azure endpoint. */
    class Endpoint(val url: String, val azure: Boolean)

    companion object {
        const val DEFAULT_MODEL = "whisper-1"
        const val DEFAULT_AZURE_API_VERSION = "2024-10-21"
        const val INVALID_MESSAGE = "The custom transcription endpoint is invalid or unsupported."

        private val AZURE_HOST_SUFFIXES = listOf(".openai.azure.com", ".cognitiveservices.azure.com", ".services.ai.azure.com")

        /** Path suffix to what replaces it, longest first, applied in this order. */
        private val SUFFIXES = listOf(
            "/v1/chat/completions" to "/v1", "/chat/completions" to "",
            "/v1/responses" to "/v1", "/responses" to "",
            "/v1/models" to "/v1", "/models" to "",
            "/v1/audio/transcriptions" to "/v1", "/audio/transcriptions" to "",
            "/v1/audio/translations" to "/v1", "/audio/translations" to "",
        )

        /**
         * The URL to POST to. Blank gives `NOT_CONFIGURED` "No server URL is set for the custom endpoint."; a URL that
         * is not https (or http to a private host) gives `OTHER` with [INVALID_MESSAGE].
         */
        fun resolveEndpoint(configured: String, model: String): Endpoint {
            val raw = configured.trim()
            if (raw.isEmpty()) {
                throw SttException(SttErrorCode.NOT_CONFIGURED, SttErrors.messageFor(SttErrorCode.NOT_CONFIGURED, SttErrors.SELF_HOSTED_NAME, null, true))
            }
            val withScheme = withHttpsScheme(raw)
            val base = normalizeBaseUrl(withScheme)
            if (base.isEmpty() || !UrlPolicy.isAllowed(base)) throw SttException(SttErrorCode.OTHER, INVALID_MESSAGE, "endpoint rejected by the URL policy")
            val azure = isAzureEndpoint(base)
            val url = if (azure) azureTranscriptionUrl(withScheme, model) ?: buildApiUrl(base, "/audio/transcriptions") else buildApiUrl(base, "/audio/transcriptions")
            return Endpoint(url, azure)
        }

        /** The origin to warm up for [configured], or null when blank or not allowed (same rules as [resolveEndpoint]). */
        fun prewarmUrl(configured: String): String? {
            val raw = configured.trim().takeIf { it.isNotEmpty() } ?: return null
            val base = normalizeBaseUrl(withHttpsScheme(raw))
            return base.takeIf { it.isNotEmpty() && UrlPolicy.isAllowed(it) }
        }

        private fun withHttpsScheme(url: String) = if ("://" in url) url else "https://$url"

        /** Splits [url] into path-and-origin, `?query` and `#hash`. */
        private fun splitDecorators(url: String): Triple<String, String, String> {
            val hashAt = url.indexOf('#')
            val rest = if (hashAt >= 0) url.substring(0, hashAt) else url
            val hash = if (hashAt >= 0) url.substring(hashAt) else ""
            val queryAt = rest.indexOf('?')
            val path = if (queryAt >= 0) rest.substring(0, queryAt) else rest
            val query = if (queryAt >= 0) rest.substring(queryAt) else ""
            return Triple(path, query, hash)
        }

        /** Strips well-known API suffixes (`/v1/chat/completions`, `/audio/transcriptions`, ...) and trailing slashes, keeping any query. */
        fun normalizeBaseUrl(value: String): String {
            val v = value.trim()
            if (v.isEmpty()) return ""
            val (rawPath, query, hash) = splitDecorators(v)
            var path = rawPath.trimEnd('/')
            for ((suffix, replacement) in SUFFIXES) {
                if (path.lowercase(Locale.ROOT).endsWith(suffix)) {
                    path = (path.substring(0, path.length - suffix.length) + replacement).trimEnd('/')
                }
            }
            return path.trimEnd('/') + query + hash
        }

        private fun buildApiUrl(base: String, path: String): String {
            val (originPath, query, hash) = splitDecorators(base)
            return originPath + path + query + hash
        }

        fun isAzureEndpoint(url: String): Boolean {
            val host = UrlPolicy.parse(url)?.host ?: return false
            return AZURE_HOST_SUFFIXES.any { host.endsWith(it) }
        }

        /** Deployment-style Azure URL; an already complete `.../audio/transcriptions` URL is kept (minus `#hash`). */
        private fun azureTranscriptionUrl(raw: String, deployment: String): String? {
            val p = UrlPolicy.parse(raw) ?: return null
            val path = p.path.trimEnd('/').lowercase(Locale.ROOT)
            if (path.endsWith("/audio/transcriptions") || path.endsWith("/audio/translations")) return raw.substringBefore('#')
            val name = deployment.trim().takeIf { it.isNotEmpty() } ?: return null
            val version = p.query.split('&').firstNotNullOfOrNull { kv -> kv.removePrefix("api-version=").takeIf { kv.startsWith("api-version=") && it.isNotEmpty() } }
                ?: DEFAULT_AZURE_API_VERSION
            return "${p.origin}/openai/deployments/${SttPrompt.percentEncode(name)}/audio/transcriptions?api-version=$version"
        }
    }
}
