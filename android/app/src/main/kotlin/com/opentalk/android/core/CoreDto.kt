package com.opentalk.android.core

import com.opentalk.android.api.DictAddResult
import com.opentalk.android.api.DictBudget
import com.opentalk.android.api.DictImport
import com.opentalk.android.api.DictMerge
import com.opentalk.android.api.LlmModelInfo
import com.opentalk.android.api.LlmProviderInfo
import com.opentalk.android.api.Registries
import com.opentalk.android.api.SttModelInfo
import com.opentalk.android.api.SttProviderInfo
import com.opentalk.android.model.RewriteDetection
import com.opentalk.android.model.Snippet
import com.opentalk.android.model.ValidationResult
import kotlinx.serialization.Serializable

/**
 * Wire shapes of the JSON `value`s the Rust bridge returns (PLAN 5.5), decoded with [CoreJson.json] and mapped to
 * the frozen `api` models. Kept separate from those models so a wire rename touches only this file.
 */

@Serializable
internal data class RewriteDetectionDto(
    val kind: String,
    val body: String = "",
    val instructions: String? = null,
    val phraseProblem: String? = null,
) {
    fun toModel(): RewriteDetection {
        val k = when (kind) {
            "no_match" -> RewriteDetection.Kind.NO_MATCH
            "only_phrase" -> RewriteDetection.Kind.ONLY_PHRASE
            "match" -> RewriteDetection.Kind.MATCH
            else -> throw com.opentalk.android.api.CoreException("unknown rewrite detection kind")
        }
        return RewriteDetection(k, body, instructions, phraseProblem)
    }
}

@Serializable
internal data class ValidationDto(val ok: Boolean, val text: String? = null, val error: String? = null) {
    fun toModel() = ValidationResult(ok, text, error)
}

@Serializable
internal data class DictAddDto(val words: List<String> = emptyList(), val added: Int = 0) {
    fun toModel() = DictAddResult(words, added)
}

@Serializable
internal data class DictBudgetDto(
    val provider: String = "",
    val maxChars: Int? = null,
    val maxTerms: Int? = null,
    val unused: Boolean = false,
    val warning: String? = null,
    val fitting: Int = 0,
    val total: Int = 0,
) {
    fun toModel() = DictBudget(provider, maxChars, maxTerms, unused, warning, fitting, total)
}

@Serializable
internal data class DictImportDto(val words: List<String> = emptyList(), val snippets: List<Snippet> = emptyList()) {
    fun toModel() = DictImport(words, snippets)
}

@Serializable
internal data class DictMergeDto(val snippets: List<Snippet> = emptyList(), val added: Int = 0) {
    fun toModel() = DictMerge(snippets, added)
}

@Serializable
internal data class SttModelDto(
    val id: String,
    val name: String = "",
    val desc: String = "",
    val streaming: Boolean = false,
    val streamingOnly: Boolean = false,
)

@Serializable
internal data class SttProviderDto(
    val id: String,
    val name: String = "",
    val secret: String = "",
    val keyUrl: String = "",
    val defaultModel: String = "",
    val models: List<SttModelDto> = emptyList(),
)

@Serializable
internal data class LlmModelDto(val id: String, val name: String = "")

@Serializable
internal data class LlmProviderDto(
    val id: String,
    val name: String = "",
    val baseUrl: String = "",
    val secret: String = "",
    val keyUrl: String = "",
    val enterprise: Boolean = false,
    val defaultModel: String = "",
    val models: List<LlmModelDto> = emptyList(),
)

@Serializable
internal data class RegistriesDto(val stt: List<SttProviderDto> = emptyList(), val llm: List<LlmProviderDto> = emptyList()) {
    fun toModel() = Registries(
        stt = stt.map { p ->
            SttProviderInfo(
                id = p.id,
                name = p.name,
                secretName = p.secret,
                keyUrl = p.keyUrl,
                models = p.models.map { m -> SttModelInfo(m.id, m.name, m.desc, m.streaming, m.streamingOnly) },
                defaultModel = p.defaultModel,
            )
        },
        llm = llm.map { p ->
            LlmProviderInfo(
                id = p.id,
                name = p.name,
                baseUrl = p.baseUrl,
                secretName = p.secret,
                keyUrl = p.keyUrl,
                enterprise = p.enterprise,
                models = p.models.map { m -> LlmModelInfo(m.id, m.name) },
                defaultModel = p.defaultModel,
            )
        },
    )
}
