package com.opentalk.android.ui.cleanup

import com.opentalk.android.R
import com.opentalk.android.api.LlmProviderInfo
import com.opentalk.android.api.Registries
import com.opentalk.android.model.LlmProviderId
import com.opentalk.android.model.LlmTask
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.llmModel
import com.opentalk.android.ui.stt.KeySpec

/** Why the AI provider cannot work yet (desktop `cleanup.rs` banners). */
enum class AiProblem { NOT_SET_UP, NO_KEY }

/** Pure rules of the Cleanup & AI screen (port of the relevant parts of `core/settings_logic.rs` and `cleanup.rs`). */
object CleanupLogic {
    /** Text the "Run on a sample" test cleans (desktop `SAMPLE_TEXT`). */
    const val SAMPLE_TEXT: String =
        "um so i think we should uh ship the new release on friday you know because the the client is waiting"

    /** Bedrock (SigV4) and Vertex (JWT) are deferred on Android (PLAN section 13), so they are not offered. */
    private val DEFERRED = setOf(LlmProviderId.BEDROCK.wire, LlmProviderId.VERTEX.wire)

    fun isOffered(p: LlmProviderInfo): Boolean = LlmProviderId.fromWire(p.id) != null && p.id !in DEFERRED

    fun providers(reg: Registries): List<LlmProviderInfo> = reg.llm.filter(::isOffered)

    fun keyFields(p: LlmProviderInfo): List<KeySpec> = when (p.id) {
        LlmProviderId.CUSTOM.wire -> listOf(KeySpec(p.secretName, R.string.ui_stt_key_optional, required = false))
        else -> listOf(KeySpec(p.secretName, R.string.ui_stt_key, keyUrl = p.keyUrl.ifBlank { null }))
    }

    /** What the prompt editor shows: the saved custom prompt, else the default (`editor_text`). */
    fun editorText(custom: String, default: String): String = if (custom.isBlank()) default else custom

    /** What to store after an edit: nothing (use the default) when the text equals the default (`stored_prompt`). */
    fun storedPrompt(edited: String, default: String): String =
        if (edited.isBlank() || edited.trim() == default.trim()) "" else edited

    /** Whether the AI features that need a model are switched on. */
    fun aiNeeded(cfg: OtConfig): Boolean = cfg.aiCleanup.enabled || cfg.aiCleanup.rewriteEnabled

    /**
     * The first reason the provider cannot be used by the features that are on, or null when it is ready.
     * [forSample] checks the provider as if AI cleanup were on (the "Run on a sample" button).
     */
    fun problem(cfg: OtConfig, reg: Registries, hasSecret: (String) -> Boolean, forSample: Boolean = false): AiProblem? {
        val ai = cfg.aiCleanup
        val cleanup = ai.enabled || forSample
        val rewrite = ai.rewriteEnabled && !forSample
        if (!cleanup && !rewrite) return null
        val info = reg.llm.firstOrNull { it.id == ai.provider }?.takeIf(::isOffered) ?: return AiProblem.NOT_SET_UP
        when (info.id) {
            LlmProviderId.CUSTOM.wire -> if (ai.customBaseUrl.isBlank()) return AiProblem.NOT_SET_UP
            LlmProviderId.AZURE_OPENAI.wire -> {
                if (ai.azureEndpoint.isBlank()) return AiProblem.NOT_SET_UP
                if (cleanup && ai.azureDeployment.isBlank()) return AiProblem.NOT_SET_UP
                if (rewrite && ai.rewriteAzureDeployment.isBlank() && ai.azureDeployment.isBlank()) return AiProblem.NOT_SET_UP
            }
            else -> {
                if (cleanup && cfg.llmModel(LlmTask.CLEANUP, reg).isBlank()) return AiProblem.NOT_SET_UP
                if (rewrite && cfg.llmModel(LlmTask.REWRITE, reg).isBlank()) return AiProblem.NOT_SET_UP
            }
        }
        if (info.id != LlmProviderId.CUSTOM.wire && !hasSecret(info.secretName)) return AiProblem.NO_KEY
        return null
    }
}
