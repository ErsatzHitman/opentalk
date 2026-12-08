package com.opentalk.android.testing

import com.opentalk.android.NativeApi

/**
 * [NativeApi] returning canned JSON envelopes, so no test ever loads the `.so`. Set `replies["cleanup"] = ok("\"hi\"")`;
 * every call is recorded in [calls] as (function name, arguments). An unset function answers `ok:false`.
 */
internal class FakeNativeApi : NativeApi {
    val replies = mutableMapOf<String, String?>()
    val calls = mutableListOf<Pair<String, List<Any?>>>()

    fun ok(valueJson: String) = """{"ok":true,"value":$valueJson}"""

    fun error(message: String) = """{"ok":false,"error":${kotlinx.serialization.json.JsonPrimitive(message)}}"""

    private fun reply(name: String, vararg args: Any?): String {
        calls += name to args.toList()
        return (if (replies.containsKey(name)) replies[name] else error("no canned reply for $name")) ?: NULL_REPLY
    }

    /** What a JNI function returns when it could not build the Java string (Kotlin sees null). */
    @Suppress("CAST_NEVER_SUCCEEDS", "UNCHECKED_CAST")
    private val NULL_REPLY: String get() = null as String

    override fun init(filesDir: String) = reply("init", filesDir)
    override fun version() = reply("version")
    override fun cleanup(text: String, configJson: String, detectedLang: String, speechMs: Long) = reply("cleanup", text, configJson, detectedLang, speechMs)
    override fun detectRewrite(cleanedText: String, configJson: String, lang: String) = reply("detectRewrite", cleanedText, configJson, lang)
    override fun checkTriggerPhrase(phrase: String, fillerMode: String, lang: String) = reply("checkTriggerPhrase", phrase, fillerMode, lang)
    override fun rewriteWordCount(text: String) = reply("rewriteWordCount", text)
    override fun expandSnippets(text: String, snippetsJson: String) = reply("expandSnippets", text, snippetsJson)
    override fun hintWords(dictionaryJson: String, snippetsJson: String) = reply("hintWords", dictionaryJson, snippetsJson)
    override fun buildSttPrompt(wordsJson: String, maxChars: Int) = reply("buildSttPrompt", wordsJson, maxChars)
    override fun isPromptEcho(text: String, prompt: String) = reply("isPromptEcho", text, prompt)
    override fun cleanupSystemPrompt(customPrompt: String, lang: String, hintsJson: String) = reply("cleanupSystemPrompt", customPrompt, lang, hintsJson)
    override fun rewriteSystemPrompt(lang: String, hintsJson: String, instructions: String) = reply("rewriteSystemPrompt", lang, hintsJson, instructions)
    override fun userMessage(kind: String, text: String) = reply("userMessage", kind, text)
    override fun validate(kind: String, input: String, output: String) = reply("validate", kind, input, output)
    override fun sanitize(output: String, raw: String) = reply("sanitize", output, raw)
    override fun registries() = reply("registries")
    override fun defaultConfigJson() = reply("defaultConfigJson")
    override fun dictAddWords(existingJson: String, input: String) = reply("dictAddWords", existingJson, input)
    override fun dictFilter(wordsJson: String, query: String) = reply("dictFilter", wordsJson, query)
    override fun dictBudget(configJson: String) = reply("dictBudget", configJson)
    override fun dictParseImport(text: String) = reply("dictParseImport", text)
    override fun dictExportWords(wordsJson: String) = reply("dictExportWords", wordsJson)
    override fun dictExportSnippets(snippetsJson: String) = reply("dictExportSnippets", snippetsJson)
    override fun dictMergeSnippets(listJson: String, incomingJson: String) = reply("dictMergeSnippets", listJson, incomingJson)
    override fun dictTriggerTaken(snippetsJson: String, skip: Int, trigger: String) = reply("dictTriggerTaken", snippetsJson, skip, trigger)
}
