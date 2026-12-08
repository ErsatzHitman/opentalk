package com.opentalk.android.llm

import com.opentalk.android.api.Registries
import com.opentalk.android.model.LlmProviderId

/**
 * What the client needs to know about a provider: API base, secret name, default model and whether it is an enterprise
 * (self-signing) provider. The source of truth is the Rust registry (`TextCore.registries().llm`, desktop
 * `llm/registry.rs`); [BUILT_IN] is the same table so a client built without a registry (and the case where the native
 * library failed to load) still works. `LlmProviderDefaultsTest` checks it against `src/llm/registry.rs`.
 */
data class LlmProviderDefaults(
    val baseUrl: String,
    val secretName: String,
    val defaultModel: String,
    val enterprise: Boolean,
) {
    companion object {
        val BUILT_IN: Map<LlmProviderId, LlmProviderDefaults> = mapOf(
            LlmProviderId.OPENAI to LlmProviderDefaults("https://api.openai.com/v1", "openai", "gpt-5-nano", false),
            LlmProviderId.ANTHROPIC to LlmProviderDefaults("https://api.anthropic.com/v1", "anthropic", "claude-haiku-4-5", false),
            LlmProviderId.GEMINI to
                LlmProviderDefaults("https://generativelanguage.googleapis.com/v1beta", "gemini", "gemini-3.5-flash-lite", false),
            LlmProviderId.GROQ to LlmProviderDefaults("https://api.groq.com/openai/v1", "groq", "openai/gpt-oss-20b", false),
            LlmProviderId.OPENROUTER to LlmProviderDefaults(
                "https://openrouter.ai/api/v1", "openrouter", "nvidia/nemotron-3-super-120b-a12b:free", false,
            ),
            LlmProviderId.CUSTOM to LlmProviderDefaults("", "custom_llm", "", false),
            LlmProviderId.AZURE_OPENAI to LlmProviderDefaults("", "azure_openai", "", true),
            LlmProviderId.BEDROCK to LlmProviderDefaults("", "aws_access_key_id", "anthropic.claude-haiku-4-5", true),
            LlmProviderId.VERTEX to LlmProviderDefaults("", "vertex_service_account_json", "gemini-3.5-flash-lite", true),
        )

        /** The registry entry of [provider] when [registries] has one, else [BUILT_IN]. */
        fun resolve(provider: LlmProviderId, registries: Registries?): LlmProviderDefaults {
            val builtIn = BUILT_IN.getValue(provider)
            val info = registries?.llm?.firstOrNull { it.id == provider.wire } ?: return builtIn
            return LlmProviderDefaults(
                baseUrl = info.baseUrl,
                secretName = info.secretName.ifBlank { builtIn.secretName },
                defaultModel = info.defaultModel,
                enterprise = info.enterprise,
            )
        }
    }
}
