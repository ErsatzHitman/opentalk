package com.opentalk.android.llm

import com.opentalk.android.api.CoreException
import com.opentalk.android.api.HttpTransport
import com.opentalk.android.api.LlmClient
import com.opentalk.android.api.Registries
import com.opentalk.android.api.SecretStore
import com.opentalk.android.llm.providers.AnthropicProvider
import com.opentalk.android.llm.providers.AzureCall
import com.opentalk.android.llm.providers.AzureOpenAiProvider
import com.opentalk.android.llm.providers.ChatCompletionsProvider
import com.opentalk.android.llm.providers.GeminiGenerateProvider
import com.opentalk.android.llm.providers.LlmCall
import com.opentalk.android.llm.providers.OpenAiResponsesProvider
import com.opentalk.android.model.LlmError
import com.opentalk.android.model.LlmException
import com.opentalk.android.model.LlmProviderId
import com.opentalk.android.model.LlmTask
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.rewriteTriggerEffective
import com.opentalk.android.util.OtLog
import com.opentalk.android.util.UrlPolicy
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Port of desktop `llm/mod.rs`: one completion with the configured provider (PLAN 11.1 / 11.2). No retries (except the
 * single Azure shape retry), a hard `withTimeout(timeout + 300 ms)` guard giving [LlmError.Timeout].
 *
 * [registries] supplies the Rust registry (`core.registries()`); a null result, or an exception from it, falls back to
 * [LlmProviderDefaults.BUILT_IN]. It is only read when needed and a successful answer is cached.
 */
class DefaultLlmClient(
    private val http: HttpTransport,
    private val secrets: SecretStore,
    private val registries: () -> Registries? = { null },
) : LlmClient {
    @Volatile
    private var cachedRegistries: Registries? = null

    private fun registry(): Registries? {
        cachedRegistries?.let { return it }
        val fresh = try {
            registries()
        } catch (_: CoreException) {
            null
        }
        cachedRegistries = fresh
        return fresh
    }

    private fun defaults(provider: LlmProviderId) = LlmProviderDefaults.resolve(provider, registry())

    override suspend fun complete(task: LlmTask, cfg: OtConfig, system: String, user: String): String {
        val provider = LlmProviderId.fromWire(cfg.aiCleanup.provider) ?: throw notConfigured()
        // Bedrock and Vertex are deferred on Android (PLAN section 13).
        if (provider == LlmProviderId.BEDROCK || provider == LlmProviderId.VERTEX) throw notConfigured()
        val timeoutMs = LlmModelRules.timeoutMs(task, cfg)
        val chars = inputChars(user)
        val started = System.nanoTime()
        val plan = plan(provider, task, cfg, system, user, chars, timeoutMs)
        val guard = timeoutMs + LlmModelRules.GUARD_SLACK_MS
        val text = withTimeoutOrNull(guard) {
            when (plan) {
                is Plan.Simple -> when (provider) {
                    LlmProviderId.OPENAI -> OpenAiResponsesProvider.complete(http, plan.call)
                    LlmProviderId.ANTHROPIC -> AnthropicProvider.complete(http, plan.call)
                    LlmProviderId.GEMINI -> GeminiGenerateProvider.complete(http, plan.call)
                    else -> ChatCompletionsProvider.complete(http, plan.call)
                }
                is Plan.Azure -> AzureOpenAiProvider.complete(http, plan.call, LlmDeadline(timeoutMs))
            }
        } ?: throw LlmException(LlmError.Timeout)
        OtLog.d(TAG, "llm ${provider.wire} ${task.wire} answered in ${(System.nanoTime() - started) / 1_000_000} ms")
        return text
    }

    override fun prewarm(cfg: OtConfig) {
        val ai = cfg.aiCleanup
        if (!ai.enabled && cfg.rewriteTriggerEffective() == null) return
        val provider = LlmProviderId.fromWire(ai.provider) ?: return
        val info = defaults(provider)
        if (info.enterprise) return
        val base = if (provider == LlmProviderId.CUSTOM) ai.customBaseUrl.trim() else info.baseUrl
        val parsed = UrlPolicy.parse(base) ?: return
        if (parsed.scheme != "https") return // a LAN or local server needs no warm-up
        if (secrets.get(info.secretName).isNullOrBlank()) return
        http.prewarm(parsed.origin)
    }

    private sealed interface Plan {
        class Simple(val call: LlmCall) : Plan
        class Azure(val call: AzureCall) : Plan
    }

    private fun plan(
        provider: LlmProviderId,
        task: LlmTask,
        cfg: OtConfig,
        system: String,
        user: String,
        inputChars: Int,
        timeoutMs: Long,
    ): Plan {
        val ai = cfg.aiCleanup
        val info = defaults(provider)
        val models = if (task == LlmTask.CLEANUP) ai.models else ai.rewriteModels
        val model = models[provider.wire]?.trim().orEmpty().ifEmpty { info.defaultModel }
        val budget = LlmModelRules.maxTokens(inputChars, provider, model, guided = task == LlmTask.GUIDED_REWRITE)
        val key = secrets.get(info.secretName)?.trim().orEmpty()

        if (provider == LlmProviderId.AZURE_OPENAI) {
            val endpoint = AzureOpenAiProvider.normalizeEndpoint(ai.azureEndpoint) ?: throw notConfigured()
            val rewriteDeployment = ai.rewriteAzureDeployment.trim()
            val deployment = (if (task != LlmTask.CLEANUP && rewriteDeployment.isNotEmpty()) rewriteDeployment else ai.azureDeployment.trim())
                .ifEmpty { model }
            if (deployment.isEmpty() || key.isEmpty()) throw notConfigured()
            val version = ai.azureApiVersion.trim().ifEmpty { AzureOpenAiProvider.DEFAULT_API_VERSION }
            return Plan.Azure(
                AzureCall(
                    endpoint = endpoint,
                    deployment = deployment,
                    model = ai.azureModel.trim().ifEmpty { deployment },
                    apiVersion = version,
                    key = key,
                    system = system,
                    user = user,
                    maxTokens = budget,
                ),
            )
        }

        if (model.isBlank()) throw notConfigured()
        val base = if (provider == LlmProviderId.CUSTOM) ai.customBaseUrl.trim().trimEnd('/') else info.baseUrl.trim().trimEnd('/')
        if (base.isEmpty()) throw notConfigured()
        if (provider == LlmProviderId.CUSTOM && !UrlPolicy.isAllowed(base)) {
            // https, or http to a private host only: the key and the dictation must not cross the internet in clear text.
            OtLog.w(TAG, "custom LLM base URL rejected by UrlPolicy")
            throw notConfigured()
        }
        // A key is required everywhere except Custom (LAN / self-hosted servers often run open).
        if (key.isEmpty() && provider != LlmProviderId.CUSTOM) throw notConfigured()
        return Plan.Simple(
            LlmCall(
                baseUrl = base,
                model = model,
                key = key,
                system = system,
                user = user,
                maxTokens = budget,
                timeoutMs = timeoutMs,
                openRouter = provider == LlmProviderId.OPENROUTER,
            ),
        )
    }

    private fun notConfigured() = LlmException(LlmError.NotConfigured)

    companion object {
        private const val TAG = "LlmClient"
        private const val OPEN_TAG = "<transcript>\n"
        private const val CLOSE_TAG = "\n</transcript>"

        /**
         * Characters of dictated text in [user]: the text between the `<transcript>` tags of the Rust user message (the
         * wrapper is about 60 characters of noise), else the whole message. Code points, like Rust `chars().count()`.
         */
        internal fun inputChars(user: String): Int {
            val start = user.indexOf(OPEN_TAG)
            val end = user.lastIndexOf(CLOSE_TAG)
            val text = if (start >= 0 && end > start + OPEN_TAG.length - 1) user.substring(start + OPEN_TAG.length, end) else user
            return text.codePointCount(0, text.length)
        }
    }
}
