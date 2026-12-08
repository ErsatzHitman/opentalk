package com.opentalk.android.core

import com.opentalk.android.NativeApi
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
 * [TextCore] over the JNI [NativeApi] (Package 1 implements; P0 ships the contract and the `available` flag).
 * `OpenTalkApp` calls [markUnavailable] when the native library cannot be loaded; every member then throws
 * [CoreException], which the text pipeline degrades to raw text.
 */
@Suppress("unused") // P0 stub: `native` is used by Package 1
class RustTextCore internal constructor(private val native: NativeApi) : TextCore {
    override val available: Boolean get() = nativeLoaded

    private fun notReady(): Nothing =
        throw CoreException(if (nativeLoaded) "text core bridge is not implemented yet" else "native text core is unavailable")

    override fun cleanup(text: String, cfg: OtConfig, detectedLang: String?, speechMs: Long?): String = notReady()
    override fun detectRewrite(cleaned: String, cfg: OtConfig, lang: String?): RewriteDetection = notReady()
    override fun checkTriggerPhrase(phrase: String, fillerMode: String, lang: String?): String? = notReady()
    override fun rewriteWordCount(text: String): Int = notReady()
    override fun expandSnippets(text: String, snippets: List<Snippet>): String = notReady()
    override fun hintWords(dictionary: List<String>, snippets: List<Snippet>): List<String> = notReady()
    override fun buildSttPrompt(words: List<String>, maxChars: Int): String = notReady()
    override fun isPromptEcho(text: String, prompt: String): Boolean = notReady()
    override fun cleanupSystemPrompt(customPrompt: String, lang: String?, hints: List<String>): String = notReady()
    override fun rewriteSystemPrompt(lang: String?, hints: List<String>, instructions: String?): String = notReady()
    override fun userMessage(task: LlmTask, text: String): String = notReady()
    override fun validate(task: LlmTask, input: String, output: String): ValidationResult = notReady()
    override fun sanitize(output: String, raw: String): String = notReady()
    override fun registries(): Registries = notReady()
    override fun defaultConfig(): OtConfig = notReady()
    override fun version(): String = notReady()
    override fun dictAddWords(existing: List<String>, input: String): DictAddResult = notReady()
    override fun dictFilter(words: List<String>, query: String): List<Int> = notReady()
    override fun dictBudget(cfg: OtConfig): DictBudget = notReady()
    override fun dictParseImport(text: String): DictImport = notReady()
    override fun dictExportWords(words: List<String>): String = notReady()
    override fun dictExportSnippets(snippets: List<Snippet>): String = notReady()
    override fun dictMergeSnippets(list: List<Snippet>, incoming: List<Snippet>): DictMerge = notReady()
    override fun dictTriggerTaken(snippets: List<Snippet>, skipIndex: Int, trigger: String): Boolean = notReady()

    companion object {
        @Volatile
        private var nativeLoaded = true

        /** Called by `OpenTalkApp` when `System.loadLibrary` failed. */
        fun markUnavailable() {
            nativeLoaded = false
        }
    }
}
