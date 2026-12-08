package com.opentalk.android.stt.providers

import com.opentalk.android.api.HttpBody
import com.opentalk.android.api.HttpException
import com.opentalk.android.api.HttpRequest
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
import com.opentalk.android.stt.SttLimits
import com.opentalk.android.stt.SttPrompt
import com.opentalk.android.stt.SttSupport
import com.opentalk.android.stt.asArray
import com.opentalk.android.stt.asString
import com.opentalk.android.stt.get
import com.opentalk.android.util.OtLog
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Corti batch dictation: OAuth client-credentials, then the interaction flow (create interaction, upload recording,
 * request transcript), and finally a fire-and-forget DELETE of the interaction so no dictation audio persists on
 * Corti's servers (Package 2).
 *
 * Credentials: `apiKey` = client id; `extra` = `client_secret`, `environment` (`us` | `eu`, default `us`), `tenant`
 * (default `base`). The access token is cached per credential set until `expires_in - 30 s` (default 300 s).
 */
class CortiProvider(
    private val http: HttpTransport,
    private val cleanupScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val newId: () -> String = { UUID.randomUUID().toString() },
) : SttProvider {
    override val id: SttProviderId = SttProviderId.CORTI

    private class CachedToken(val value: String, val expiresAtMs: Long)

    private val tokens = ConcurrentHashMap<String, CachedToken>()

    /** Resolved hosts of one environment / tenant. */
    class Target(val environment: String, val tenant: String, val api: String, val tokenUrl: String)

    override suspend fun transcribe(wav: ByteArray, opts: SttOptions, creds: SttCredentials, cfg: OtConfig): Transcript {
        val clientId = SttSupport.apiKey(creds, NAME)
        val clientSecret = SttSupport.extra(creds, "client_secret") ?: throw SttErrors.notConfigured(NAME)
        val target = resolveTarget(SttSupport.extra(creds, "environment"), SttSupport.extra(creds, "tenant"))
        SttSupport.checkSize(NAME, false, wav.size, SttLimits.BYOK_FILE_LIMIT)
        val timeout = SttSupport.timeoutMs(opts)

        val token = token(target, clientId, clientSecret)
        // Everything credential-shaped: the client id / secret and the minted access token.
        val secrets = listOf(clientId, clientSecret, token)
        val headers = mapOf("Authorization" to "Bearer $token", "Tenant-Name" to target.tenant)
        val cacheKey = cacheKey(target, clientId, clientSecret)

        suspend fun call(url: String, body: HttpBody): JsonElement {
            val resp = try {
                SttSupport.send(http, SttSupport.post(url, headers, body, timeout), NAME, null, false, secrets)
            } catch (e: SttException) {
                if (e.code == SttErrorCode.AUTH_FAILED) tokens.remove(cacheKey)
                throw e
            }
            return SttSupport.parseJson(resp.text, NAME, false)
        }

        val created = call(
            "${target.api}/interactions/",
            SttSupport.jsonBody(
                buildJsonObject {
                    put(
                        "encounter",
                        buildJsonObject {
                            put("identifier", "opentalk-${newId()}")
                            put("status", "completed")
                            put("type", "consultation")
                        },
                    )
                },
            ),
        )
        val interaction = field(created, "interactionId")
        val interactionUrl = "${target.api}/interactions/${SttPrompt.percentEncode(interaction)}"
        try {
            val rec = call("$interactionUrl/recordings/", HttpBody.Bytes("application/octet-stream", wav))
            val recording = field(rec, "recordingId")
            // Corti needs a concrete primaryLanguage; default to English when auto-detecting.
            val language = SttPrompt.languageOrNull(opts.language)?.let { SttPrompt.baseLang(it) } ?: "en"
            val tr = call(
                "$interactionUrl/transcripts/",
                SttSupport.jsonBody(
                    buildJsonObject {
                        put("recordingId", recording)
                        put("primaryLanguage", language)
                        put("isDictation", true)
                    },
                ),
            )
            val text = tr["transcripts"].asArray().orEmpty().mapNotNull { it["text"].asString() }.joinToString(" ")
            return Transcript(text, null, id.wire, SttSupport.modelOr(opts, DEFAULT_MODEL))
        } finally {
            // Dictation audio must not persist on Corti: deleting the interaction cascades to its recordings and
            // transcripts. Off the critical path, and also when the transcript failed or the caller cancelled.
            deleteLater(interactionUrl, headers)
        }
    }

    private fun field(v: JsonElement, name: String): String =
        v[name].asString() ?: throw SttErrors.badResponse(NAME, false, "no `$name`", SttSupport.shape(v))

    private fun deleteLater(url: String, headers: Map<String, String>) {
        cleanupScope.launch {
            try {
                val resp = http.execute(HttpRequest("DELETE", url, headers, null, DELETE_TIMEOUT_MS))
                if (resp.status !in 200..299) OtLog.w(TAG, "Corti interaction delete failed: HTTP ${resp.status}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpException) {
                OtLog.w(TAG, "Corti interaction delete failed: ${if (e.timeout) "timeout" else "network error"}")
            } catch (e: RuntimeException) {
                OtLog.w(TAG, "Corti interaction delete failed: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun cacheKey(t: Target, clientId: String, clientSecret: String): String {
        // The secret is part of the key (digested) so edited credentials always re-authenticate.
        val digest = MessageDigest.getInstance("SHA-256").digest(clientSecret.toByteArray(Charsets.UTF_8))
        val short = digest.take(8).joinToString("") { "%02x".format(it) }
        return "${t.tokenUrl}/${t.environment}/${t.tenant}/$clientId/$short"
    }

    private suspend fun token(t: Target, clientId: String, clientSecret: String): String {
        val key = cacheKey(t, clientId, clientSecret)
        tokens[key]?.takeIf { nowMs() < it.expiresAtMs }?.let { return it.value }
        val resp = SttSupport.send(
            http,
            SttSupport.post(
                t.tokenUrl, emptyMap(),
                HttpBody.Form(
                    listOf("grant_type" to "client_credentials", "client_id" to clientId, "client_secret" to clientSecret, "scope" to "openid"),
                ),
                TOKEN_TIMEOUT_MS,
            ),
            NAME, null, false, listOf(clientId, clientSecret),
        )
        val json = SttSupport.parseJson(resp.text, NAME, false)
        val access = json["access_token"].asString()?.takeIf { it.isNotEmpty() }
            ?: throw SttException(SttErrorCode.AUTH_FAILED, "Corti authentication failed: no access token in response")
        val ttlSec = (json["expires_in"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()?.takeIf { it > 0 } ?: DEFAULT_TOKEN_TTL_SEC
        val ttlMs = (ttlSec * 1000 - TOKEN_REFRESH_MARGIN_MS).coerceAtLeast(0)
        tokens[key] = CachedToken(access, nowMs() + ttlMs)
        return access
    }

    companion object {
        const val NAME = "Corti"
        const val DEFAULT_MODEL = "corti-transcribe"
        const val TOKEN_TIMEOUT_MS = 12_000L
        const val DELETE_TIMEOUT_MS = 10_000L

        /** Corti access tokens live 5 minutes; refresh early so a request never races expiry. */
        const val TOKEN_REFRESH_MARGIN_MS = 30_000L
        private const val DEFAULT_TOKEN_TTL_SEC = 300L
        private const val TAG = "CortiStt"

        /** Hosts for [environment] (`us` | `eu`, default `us`) and [tenant] (`[A-Za-z0-9_-]+`, default `base`). */
        fun resolveTarget(environment: String?, tenant: String?): Target {
            val env = (environment ?: "us").lowercase(java.util.Locale.ROOT)
            val ten = tenant ?: "base"
            if (env != "us" && env != "eu") throw SttException(SttErrorCode.BAD_REQUEST, "Invalid Corti environment: $env")
            if (ten.isEmpty() || !ten.all { (it in 'a'..'z') || (it in 'A'..'Z') || (it in '0'..'9') || it == '_' || it == '-' }) {
                throw SttException(SttErrorCode.BAD_REQUEST, "Invalid Corti tenant name")
            }
            return Target(env, ten, "https://api.$env.corti.app/v2", "https://auth.$env.corti.app/realms/$ten/protocol/openid-connect/token")
        }

        /** Origin to warm up, or null for an invalid environment / tenant. */
        fun prewarmUrl(environment: String?, tenant: String?): String? =
            try {
                resolveTarget(environment?.trim()?.takeIf { it.isNotEmpty() }, tenant?.trim()?.takeIf { it.isNotEmpty() }).api
            } catch (e: SttException) {
                null
            }
    }
}
