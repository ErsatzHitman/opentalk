package com.opentalk.android.api

import com.opentalk.android.model.LlmTask
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.RewriteDetection
import com.opentalk.android.model.Snippet
import com.opentalk.android.model.ValidationResult

/**
 * Facade over JNI; every method may throw [CoreException]. Config-taking calls send `cfg.toCoreJson()`, never the
 * whole [OtConfig].
 */
interface TextCore {
    /** False when the native library failed to load; every other member then throws [CoreException]. */
    val available: Boolean

    /** `process_pre_llm`; "" for filler-only / hallucination. */
    fun cleanup(text: String, cfg: OtConfig, detectedLang: String?, speechMs: Long?): String
    fun detectRewrite(cleaned: String, cfg: OtConfig, lang: String?): RewriteDetection

    /** null = usable, else the Settings message. */
    fun checkTriggerPhrase(phrase: String, fillerMode: String, lang: String?): String?
    fun rewriteWordCount(text: String): Int
    fun expandSnippets(text: String, snippets: List<Snippet>): String
    fun hintWords(dictionary: List<String>, snippets: List<Snippet>): List<String>
    fun buildSttPrompt(words: List<String>, maxChars: Int): String
    fun isPromptEcho(text: String, prompt: String): Boolean
    fun cleanupSystemPrompt(customPrompt: String, lang: String?, hints: List<String>): String
    fun rewriteSystemPrompt(lang: String?, hints: List<String>, instructions: String?): String
    fun userMessage(task: LlmTask, text: String): String
    fun validate(task: LlmTask, input: String, output: String): ValidationResult
    fun sanitize(output: String, raw: String): String
    fun registries(): Registries
    fun defaultConfig(): OtConfig
    fun version(): String

    // Dictionary / snippet logic: Rust core/dictview.rs, the same code the desktop tray pages use (no Kotlin re-implementation)

    /** parse_words(input) then add_words (case-insensitive dedupe, first spelling wins). */
    fun dictAddWords(existing: List<String>, input: String): DictAddResult

    /** filter_words: indexes of the matches. */
    fun dictFilter(words: List<String>, query: String): List<Int>

    /** budget + budget_warning + fitting_count over hint_words(dictionary, snippets). */
    fun dictBudget(cfg: OtConfig): DictBudget

    /** parse_import (JSON array/object or plain text). */
    fun dictParseImport(text: String): DictImport

    /** export_words_json. */
    fun dictExportWords(words: List<String>): String

    /** export_snippets_json. */
    fun dictExportSnippets(snippets: List<Snippet>): String

    /** merge_snippets. */
    fun dictMergeSnippets(list: List<Snippet>, incoming: List<Snippet>): DictMerge

    /** trigger_taken. */
    fun dictTriggerTaken(snippets: List<Snippet>, skipIndex: Int, trigger: String): Boolean
}

class CoreException(message: String) : Exception(message)

data class DictAddResult(val words: List<String>, val added: Int)

data class DictBudget(
    val provider: String,
    val maxChars: Int?,
    val maxTerms: Int?,
    val unused: Boolean,
    val warning: String?,
    val fitting: Int,
    val total: Int,
)

data class DictImport(val words: List<String>, val snippets: List<Snippet>)

data class DictMerge(val snippets: List<Snippet>, val added: Int)

data class SttModelInfo(
    val id: String,
    val name: String,
    val description: String,
    val streaming: Boolean,
    val streamingOnly: Boolean,
)

data class SttProviderInfo(
    val id: String,
    val name: String,
    val secretName: String,
    val keyUrl: String,
    val models: List<SttModelInfo>,
    val defaultModel: String,
)

data class LlmModelInfo(val id: String, val name: String)

data class LlmProviderInfo(
    val id: String,
    val name: String,
    val baseUrl: String,
    val secretName: String,
    val keyUrl: String,
    val enterprise: Boolean,
    val models: List<LlmModelInfo>,
    val defaultModel: String,
)

data class Registries(val stt: List<SttProviderInfo>, val llm: List<LlmProviderInfo>)
