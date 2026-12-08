package com.opentalk.android.llm

import com.opentalk.android.model.LlmProviderId
import com.opentalk.android.model.LlmTask
import com.opentalk.android.model.OtConfig
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.util.Locale

/**
 * Temperature / reasoning / thinking rules per model family. Pure port of the model tables of desktop
 * `llm/providers/{mod,openai,anthropic,gemini}.rs` and `llm/enterprise/azure.rs`. No I/O, no Android classes.
 */
object LlmModelRules {
    /** Cleanup deadline when `timeout_ms` is 0 (desktop `DEFAULT_TIMEOUT_MS`). */
    const val DEFAULT_CLEANUP_TIMEOUT_MS = 4_000L

    /** Rewrite deadline when `rewrite_timeout_ms` is 0 (desktop `DEFAULT_REWRITE_TIMEOUT_MS`). */
    const val DEFAULT_REWRITE_TIMEOUT_MS = 30_000L
    const val REWRITE_TIMEOUT_MIN_MS = 250L
    const val REWRITE_TIMEOUT_MAX_MS = 60_000L

    /** The hard guard waits this long beyond the request deadline (desktop `timeout + 300 ms`). */
    const val GUARD_SLACK_MS = 300L

    private const val MAX_BUDGET = 16_384
    private const val BUDGET_FLOOR = 256
    private const val REASONING_BUDGET_FLOOR = 4_096

    /** Request deadline of [task]: cleanup 0 means 4 s; rewrite 0 means 30 s, otherwise clamped to 250..60000 ms. */
    fun timeoutMs(task: LlmTask, cfg: OtConfig): Long {
        val ai = cfg.aiCleanup
        return when (task) {
            LlmTask.CLEANUP -> if (ai.timeoutMs <= 0) DEFAULT_CLEANUP_TIMEOUT_MS else ai.timeoutMs
            LlmTask.REWRITE, LlmTask.GUIDED_REWRITE ->
                if (ai.rewriteTimeoutMs <= 0) DEFAULT_REWRITE_TIMEOUT_MS
                else ai.rewriteTimeoutMs.coerceIn(REWRITE_TIMEOUT_MIN_MS, REWRITE_TIMEOUT_MAX_MS)
        }
    }

    /**
     * Output-token budget `clamp(inputChars * 2, floor, 16384)`, floor 256 (4096 for an OpenAI reasoning model, whose
     * hidden thinking spends the same budget). [guided] doubles [inputChars] (instructions may grow the text).
     */
    fun maxTokens(inputChars: Int, provider: LlmProviderId, model: String, guided: Boolean): Int {
        val reasoning = provider == LlmProviderId.OPENAI && isOpenAiReasoning(model)
        val chars = inputChars.toLong() * if (guided) 2 else 1
        val floor = if (reasoning) REASONING_BUDGET_FLOOR else BUDGET_FLOOR
        return (chars * 2).coerceIn(floor.toLong(), MAX_BUDGET.toLong()).toInt()
    }

    /** Model id without a `vendor/` prefix, lower-cased (`openai/gpt-5-mini` becomes `gpt-5-mini`). */
    fun bareModel(model: String): String = model.substringAfterLast('/').lowercase(Locale.ROOT)

    /** `o` followed by a digit (o1, o3, o4-mini). */
    fun isOSeries(bare: String): Boolean = bare.length >= 2 && bare[0] == 'o' && bare[1] in '0'..'9'

    /** Major version of a `gpt-N...` id (`gpt-5.6-luna` is 5, `gpt-4o` is 4); null when not a gpt id. */
    fun gptMajor(bare: String): Int? {
        if (!bare.startsWith("gpt-")) return null
        return bare.removePrefix("gpt-").takeWhile { it in '0'..'9' }.toIntOrNull()
    }

    /** OpenAI reasoning models (gpt-5 and newer, o1/o3/o4...) reject `temperature`. */
    fun openaiRejectsTemperature(model: String): Boolean {
        val m = bareModel(model)
        return (gptMajor(m) ?: 0) >= 5 || isOSeries(m)
    }

    /** Does this OpenAI model spend output tokens on hidden reasoning? */
    fun isOpenAiReasoning(model: String): Boolean = openaiRejectsTemperature(model)

    /**
     * Reasoning effort to send, if any: `minimal` for gpt-5 / gpt-5-mini / gpt-5-nano, `low` for later gpt-N with N >= 5,
     * none for o-series and non-reasoning models.
     */
    fun openaiReasoningEffort(model: String): String? {
        val m = bareModel(model)
        return when {
            m == "gpt-5" || m.startsWith("gpt-5-") -> "minimal"
            (gptMajor(m) ?: 0) >= 5 -> "low"
            else -> null
        }
    }

    /**
     * Anthropic models that reject `temperature`: names containing `fable` or `mythos`, opus 5+ and opus 4.7+, sonnet 5+,
     * haiku 6+. Date stamps (>= 100) are not versions, so `claude-3-5-sonnet-20241022` is not "sonnet 20241022".
     */
    fun anthropicRejectsTemperature(model: String): Boolean {
        val m = bareModel(model)
        if ("fable" in m || "mythos" in m) return true
        for ((family, firstRejectingMajor) in listOf("opus" to 5, "sonnet" to 5, "haiku" to 6)) {
            val rest = m.split("$family-").getOrNull(1) ?: continue
            val nums = rest.split('-', '.').map { it.toIntOrNull() }
            val major = nums.getOrNull(0)?.takeIf { it < 100 } ?: continue
            val minor = nums.getOrNull(1)?.takeIf { it < 100 } ?: 0
            if (major >= firstRejectingMajor) return true
            if (family == "opus" && major == 4 && minor >= 7) return true
        }
        return false
    }

    /** Gemini 3.x: Google recommends the default temperature (1.0), lower values can loop. */
    fun isGemini3(model: String): Boolean {
        val m = model.lowercase(Locale.ROOT)
        return m.startsWith("gemini-3-") || m.startsWith("gemini-3.")
    }

    /** `models/` prefix stripped (the Gemini API accepts both spellings, the URL uses the short one). */
    fun geminiModelName(model: String): String = model.removePrefix("models/")

    /** Gemini temperature: 1 for Gemini 3, else 0. */
    fun geminiTemperature(model: String): Int = if (isGemini3(geminiModelName(model))) 1 else 0

    /** Gemma and other non-`gemini-` models served through the Gemini API reject a system instruction. */
    fun geminiSupportsSystemInstruction(model: String): Boolean =
        geminiModelName(model).lowercase(Locale.ROOT).startsWith("gemini-")

    /**
     * Thinking config that keeps latency low: 2.5 Flash / Flash-Lite `thinkingBudget 0`, 2.5 Pro `128` (cannot be switched
     * off), Gemini 3 Pro `thinkingLevel low`, other Gemini 3 `minimal`, everything else (Gemma) none.
     */
    fun geminiThinkingConfig(model: String): JsonObject? {
        val m = bareModel(geminiModelName(model))
        return when {
            m.startsWith("gemini-2.5-flash") -> buildJsonObject { put("thinkingBudget", JsonPrimitive(0)) }
            m.startsWith("gemini-2.5-pro") -> buildJsonObject { put("thinkingBudget", JsonPrimitive(128)) }
            isGemini3(m) && "pro" in m -> buildJsonObject { put("thinkingLevel", JsonPrimitive("low")) }
            isGemini3(m) -> buildJsonObject { put("thinkingLevel", JsonPrimitive("minimal")) }
            else -> null
        }
    }

    /** Azure deployments of the reasoning family (gpt-5+, o-series) reject `temperature` / `max_tokens`. */
    fun azureIsReasoning(model: String): Boolean = openaiRejectsTemperature(model)

    /** `reasoning_effort` needs api-version 2025-04-01 or later (dated), or an undated version such as `v1` / `preview`. */
    fun azureSupportsReasoningEffort(apiVersion: String): Boolean {
        val date = apiVersion.take(10)
        return if (date.length == 10 && date[0] in '0'..'9') date >= "2025-04-01" else true
    }
}
