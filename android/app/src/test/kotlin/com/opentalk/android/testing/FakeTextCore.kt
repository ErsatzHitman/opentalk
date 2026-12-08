package com.opentalk.android.testing

import com.opentalk.android.api.CoreException
import com.opentalk.android.api.DictAddResult
import com.opentalk.android.api.DictBudget
import com.opentalk.android.api.DictImport
import com.opentalk.android.api.DictMerge
import com.opentalk.android.api.Registries
import com.opentalk.android.api.TextCore
import com.opentalk.android.model.LlmTask
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.RewriteDetection
import com.opentalk.android.model.Snippet
import com.opentalk.android.model.ValidationResult

/**
 * Scriptable [TextCore]. Defaults are pass-through (cleanup returns its input, detection says NO_MATCH, validation
 * accepts). Override the `var`s per test; [failWith] makes EVERY member throw (the `available = false` behaviour).
 * The `dict*` defaults are deliberately simple: the real rules live in Rust and are tested there; UI tests only check
 * the wiring.
 */
class FakeTextCore : TextCore {
    override var available: Boolean = true
    var failWith: CoreException? = null
    val calls = mutableListOf<String>()

    var cleanupResult: (String, OtConfig, String?, Long?) -> String = { text, _, _, _ -> text }
    var detectResult: (String, OtConfig, String?) -> RewriteDetection =
        { cleaned, _, _ -> RewriteDetection(RewriteDetection.Kind.NO_MATCH, cleaned, null, null) }
    var triggerProblem: (String) -> String? = { null }
    var wordCountResult: (String) -> Int = { it.trim().split(Regex("\\s+")).count(String::isNotEmpty) }
    var registriesResult: Registries = Fixtures.registries()
    var defaultConfigResult: OtConfig = OtConfig()
    var budgetResult: (OtConfig) -> DictBudget = { cfg ->
        DictBudget("OpenAI", 900, null, false, null, cfg.dictionary.size, cfg.dictionary.size)
    }
    var validateResult: (LlmTask, String, String) -> ValidationResult = { _, _, output -> ValidationResult(true, output, null) }
    var echoResult: (String, String) -> Boolean = { _, _ -> false }

    private fun <T> call(name: String, block: () -> T): T {
        calls += name
        failWith?.let { throw it }
        return block()
    }

    override fun cleanup(text: String, cfg: OtConfig, detectedLang: String?, speechMs: Long?) =
        call("cleanup") { cleanupResult(text, cfg, detectedLang, speechMs) }

    override fun detectRewrite(cleaned: String, cfg: OtConfig, lang: String?) = call("detectRewrite") { detectResult(cleaned, cfg, lang) }
    override fun checkTriggerPhrase(phrase: String, fillerMode: String, lang: String?) = call("checkTriggerPhrase") { triggerProblem(phrase) }
    override fun rewriteWordCount(text: String) = call("rewriteWordCount") { wordCountResult(text) }
    override fun expandSnippets(text: String, snippets: List<Snippet>) = call("expandSnippets") { text }
    override fun hintWords(dictionary: List<String>, snippets: List<Snippet>) =
        call("hintWords") { dictionary + snippets.map { it.trigger } }

    override fun buildSttPrompt(words: List<String>, maxChars: Int) = call("buildSttPrompt") { words.joinToString(", ").take(maxChars) }
    override fun isPromptEcho(text: String, prompt: String) = call("isPromptEcho") { echoResult(text, prompt) }
    /** The language each `cleanupSystemPrompt` call was made with. */
    val systemPromptLangs = mutableListOf<String?>()

    override fun cleanupSystemPrompt(customPrompt: String, lang: String?, hints: List<String>) =
        call("cleanupSystemPrompt") {
            systemPromptLangs += lang
            customPrompt.ifBlank { "CLEANUP SYSTEM PROMPT" + (lang?.let { " [$it]" } ?: "") }
        }

    override fun rewriteSystemPrompt(lang: String?, hints: List<String>, instructions: String?) =
        call("rewriteSystemPrompt") { "REWRITE SYSTEM PROMPT" + (instructions?.let { " + $it" } ?: "") }

    override fun userMessage(task: LlmTask, text: String) = call("userMessage") { "${task.wire}: $text" }
    override fun validate(task: LlmTask, input: String, output: String) = call("validate") { validateResult(task, input, output) }
    override fun sanitize(output: String, raw: String) = call("sanitize") { output }
    override fun registries() = call("registries") { registriesResult }
    override fun defaultConfig() = call("defaultConfig") { defaultConfigResult }
    override fun version() = call("version") { "0.1.0-fake" }

    override fun dictAddWords(existing: List<String>, input: String): DictAddResult = call("dictAddWords") {
        val out = existing.toMutableList()
        var added = 0
        for (w in input.split(',', '\n', '\r').map(String::trim).filter(String::isNotEmpty)) {
            if (out.none { it.equals(w, ignoreCase = true) }) {
                out += w
                added++
            }
        }
        DictAddResult(out, added)
    }

    override fun dictFilter(words: List<String>, query: String): List<Int> = call("dictFilter") {
        words.indices.filter { words[it].contains(query.trim(), ignoreCase = true) }
    }

    override fun dictBudget(cfg: OtConfig) = call("dictBudget") { budgetResult(cfg) }
    var parseImportResult: (String) -> DictImport = { DictImport(emptyList(), emptyList()) }
    override fun dictParseImport(text: String) = call("dictParseImport") { parseImportResult(text) }
    override fun dictExportWords(words: List<String>) = call("dictExportWords") { words.joinToString(",", "[", "]") { "\"$it\"" } }
    override fun dictExportSnippets(snippets: List<Snippet>) = call("dictExportSnippets") { "[]" }
    override fun dictMergeSnippets(list: List<Snippet>, incoming: List<Snippet>): DictMerge = call("dictMergeSnippets") {
        val fresh = incoming.filter { n -> list.none { it.trigger.equals(n.trigger, ignoreCase = true) } }
        DictMerge(list + fresh, fresh.size)
    }

    override fun dictTriggerTaken(snippets: List<Snippet>, skipIndex: Int, trigger: String) = call("dictTriggerTaken") {
        snippets.withIndex().any { (i, s) -> i != skipIndex && s.trigger.equals(trigger, ignoreCase = true) }
    }
}
