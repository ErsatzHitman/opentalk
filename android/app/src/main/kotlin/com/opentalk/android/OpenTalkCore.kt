package com.opentalk.android

/**
 * The JNI surface of `libopentalk_android.so` (PLAN 5.4): 25 functions, each returning the UTF-8 JSON envelope
 * `{"ok":true,"value":..}` or `{"ok":false,"error":".."}` (a null return is an error too).
 *
 * FROZEN: Rust finds each function by the exact symbol `Java_com_opentalk_android_OpenTalkCore_<name>`, so neither
 * this object nor any `external` method may be renamed (R8 keeps them, `proguard-rules.pro`). Do not call this object
 * from tests: it loads the native library. Go through [NativeApi] (fake: `testing/FakeNativeApi`).
 */
object OpenTalkCore {
    init {
        System.loadLibrary("opentalk_android")
    }

    @JvmStatic external fun init(filesDir: String): String
    @JvmStatic external fun version(): String
    @JvmStatic external fun cleanup(text: String, configJson: String, detectedLang: String, speechMs: Long): String   // detectedLang "" = none; speechMs < 0 = unknown
    @JvmStatic external fun detectRewrite(cleanedText: String, configJson: String, lang: String): String
    @JvmStatic external fun checkTriggerPhrase(phrase: String, fillerMode: String, lang: String): String
    @JvmStatic external fun rewriteWordCount(text: String): String
    @JvmStatic external fun expandSnippets(text: String, snippetsJson: String): String
    @JvmStatic external fun hintWords(dictionaryJson: String, snippetsJson: String): String
    @JvmStatic external fun buildSttPrompt(wordsJson: String, maxChars: Int): String
    @JvmStatic external fun isPromptEcho(text: String, prompt: String): String
    @JvmStatic external fun cleanupSystemPrompt(customPrompt: String, lang: String, hintsJson: String): String
    @JvmStatic external fun rewriteSystemPrompt(lang: String, hintsJson: String, instructions: String): String   // instructions "" = none
    @JvmStatic external fun userMessage(kind: String, text: String): String   // kind: cleanup|rewrite|guided
    @JvmStatic external fun validate(kind: String, input: String, output: String): String
    @JvmStatic external fun sanitize(output: String, raw: String): String
    @JvmStatic external fun registries(): String
    @JvmStatic external fun defaultConfigJson(): String
    // core/dictview.rs (PLAN 5.5)
    @JvmStatic external fun dictAddWords(existingJson: String, input: String): String
    @JvmStatic external fun dictFilter(wordsJson: String, query: String): String
    @JvmStatic external fun dictBudget(configJson: String): String
    @JvmStatic external fun dictParseImport(text: String): String
    @JvmStatic external fun dictExportWords(wordsJson: String): String
    @JvmStatic external fun dictExportSnippets(snippetsJson: String): String
    @JvmStatic external fun dictMergeSnippets(listJson: String, incomingJson: String): String
    @JvmStatic external fun dictTriggerTaken(snippetsJson: String, skip: Int, trigger: String): String
}

/** The same members as [OpenTalkCore], non-external, so `RustTextCore` can be tested with a fake. */
internal interface NativeApi {
    fun init(filesDir: String): String
    fun version(): String
    fun cleanup(text: String, configJson: String, detectedLang: String, speechMs: Long): String
    fun detectRewrite(cleanedText: String, configJson: String, lang: String): String
    fun checkTriggerPhrase(phrase: String, fillerMode: String, lang: String): String
    fun rewriteWordCount(text: String): String
    fun expandSnippets(text: String, snippetsJson: String): String
    fun hintWords(dictionaryJson: String, snippetsJson: String): String
    fun buildSttPrompt(wordsJson: String, maxChars: Int): String
    fun isPromptEcho(text: String, prompt: String): String
    fun cleanupSystemPrompt(customPrompt: String, lang: String, hintsJson: String): String
    fun rewriteSystemPrompt(lang: String, hintsJson: String, instructions: String): String
    fun userMessage(kind: String, text: String): String
    fun validate(kind: String, input: String, output: String): String
    fun sanitize(output: String, raw: String): String
    fun registries(): String
    fun defaultConfigJson(): String
    fun dictAddWords(existingJson: String, input: String): String
    fun dictFilter(wordsJson: String, query: String): String
    fun dictBudget(configJson: String): String
    fun dictParseImport(text: String): String
    fun dictExportWords(wordsJson: String): String
    fun dictExportSnippets(snippetsJson: String): String
    fun dictMergeSnippets(listJson: String, incomingJson: String): String
    fun dictTriggerTaken(snippetsJson: String, skip: Int, trigger: String): String
}

/**
 * Production [NativeApi]: every member delegates to [OpenTalkCore]. The first access loads the native library, so a
 * load failure surfaces here as a `LinkageError` (`UnsatisfiedLinkError`, `ExceptionInInitializerError` or
 * `NoClassDefFoundError` afterwards); `OpenTalkApp` catches it and marks the core unavailable.
 */
internal object OpenTalkNative : NativeApi {
    override fun init(filesDir: String): String = OpenTalkCore.init(filesDir)
    override fun version(): String = OpenTalkCore.version()
    override fun cleanup(text: String, configJson: String, detectedLang: String, speechMs: Long): String = OpenTalkCore.cleanup(text, configJson, detectedLang, speechMs)
    override fun detectRewrite(cleanedText: String, configJson: String, lang: String): String = OpenTalkCore.detectRewrite(cleanedText, configJson, lang)
    override fun checkTriggerPhrase(phrase: String, fillerMode: String, lang: String): String = OpenTalkCore.checkTriggerPhrase(phrase, fillerMode, lang)
    override fun rewriteWordCount(text: String): String = OpenTalkCore.rewriteWordCount(text)
    override fun expandSnippets(text: String, snippetsJson: String): String = OpenTalkCore.expandSnippets(text, snippetsJson)
    override fun hintWords(dictionaryJson: String, snippetsJson: String): String = OpenTalkCore.hintWords(dictionaryJson, snippetsJson)
    override fun buildSttPrompt(wordsJson: String, maxChars: Int): String = OpenTalkCore.buildSttPrompt(wordsJson, maxChars)
    override fun isPromptEcho(text: String, prompt: String): String = OpenTalkCore.isPromptEcho(text, prompt)
    override fun cleanupSystemPrompt(customPrompt: String, lang: String, hintsJson: String): String = OpenTalkCore.cleanupSystemPrompt(customPrompt, lang, hintsJson)
    override fun rewriteSystemPrompt(lang: String, hintsJson: String, instructions: String): String = OpenTalkCore.rewriteSystemPrompt(lang, hintsJson, instructions)
    override fun userMessage(kind: String, text: String): String = OpenTalkCore.userMessage(kind, text)
    override fun validate(kind: String, input: String, output: String): String = OpenTalkCore.validate(kind, input, output)
    override fun sanitize(output: String, raw: String): String = OpenTalkCore.sanitize(output, raw)
    override fun registries(): String = OpenTalkCore.registries()
    override fun defaultConfigJson(): String = OpenTalkCore.defaultConfigJson()
    override fun dictAddWords(existingJson: String, input: String): String = OpenTalkCore.dictAddWords(existingJson, input)
    override fun dictFilter(wordsJson: String, query: String): String = OpenTalkCore.dictFilter(wordsJson, query)
    override fun dictBudget(configJson: String): String = OpenTalkCore.dictBudget(configJson)
    override fun dictParseImport(text: String): String = OpenTalkCore.dictParseImport(text)
    override fun dictExportWords(wordsJson: String): String = OpenTalkCore.dictExportWords(wordsJson)
    override fun dictExportSnippets(snippetsJson: String): String = OpenTalkCore.dictExportSnippets(snippetsJson)
    override fun dictMergeSnippets(listJson: String, incomingJson: String): String = OpenTalkCore.dictMergeSnippets(listJson, incomingJson)
    override fun dictTriggerTaken(snippetsJson: String, skip: Int, trigger: String): String = OpenTalkCore.dictTriggerTaken(snippetsJson, skip, trigger)
}
