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
import com.opentalk.android.model.toCoreJson
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * [TextCore] over the JNI [NativeApi] (PLAN 5.4 / 5.5). Every JNI function answers one UTF-8 JSON envelope,
 * `{"ok":true,"value":..}` or `{"ok":false,"error":".."}`; this class unwraps it, maps `value` to the `api` models and
 * turns every failure (`ok:false`, a null or malformed reply, the library being unavailable, a `LinkageError`) into a
 * [CoreException]. The text pipeline degrades a [CoreException] to raw text, so nothing here ever needs to be fatal.
 *
 * Config-taking calls send `cfg.toCoreJson()` and nothing else: the Android-only keys never reach Rust, because serde
 * rejects a known key of the wrong type. `OpenTalkApp` calls [markUnavailable] when `System.loadLibrary` failed;
 * [init] of the native library is also its job, never this class's. Neither dictated text nor keys are logged here.
 */
class RustTextCore internal constructor(private val native: NativeApi) : TextCore {
    override val available: Boolean get() = nativeLoaded

    // ---- text stages -------------------------------------------------------------------------------------------

    override fun cleanup(text: String, cfg: OtConfig, detectedLang: String?, speechMs: Long?): String =
        string(call { native.cleanup(text, cfg.toCoreJson(), detectedLang.orEmpty(), speechMs ?: UNKNOWN_SPEECH_MS) })

    override fun detectRewrite(cleaned: String, cfg: OtConfig, lang: String?): RewriteDetection =
        decode(RewriteDetectionDto.serializer(), call { native.detectRewrite(cleaned, cfg.toCoreJson(), lang.orEmpty()) }).toModel()

    override fun checkTriggerPhrase(phrase: String, fillerMode: String, lang: String?): String? =
        string(call { native.checkTriggerPhrase(phrase, fillerMode, lang.orEmpty()) }).ifEmpty { null }

    override fun rewriteWordCount(text: String): Int =
        number(call { native.rewriteWordCount(text) })

    override fun expandSnippets(text: String, snippets: List<Snippet>): String =
        string(call { native.expandSnippets(text, encode(SNIPPETS, snippets)) })

    override fun hintWords(dictionary: List<String>, snippets: List<Snippet>): List<String> =
        decode(STRINGS, call { native.hintWords(encode(STRINGS, dictionary), encode(SNIPPETS, snippets)) })

    override fun buildSttPrompt(words: List<String>, maxChars: Int): String =
        string(call { native.buildSttPrompt(encode(STRINGS, words), maxChars) })

    override fun isPromptEcho(text: String, prompt: String): Boolean =
        bool(call { native.isPromptEcho(text, prompt) })

    override fun cleanupSystemPrompt(customPrompt: String, lang: String?, hints: List<String>): String =
        string(call { native.cleanupSystemPrompt(customPrompt, lang.orEmpty(), encode(STRINGS, hints)) })

    override fun rewriteSystemPrompt(lang: String?, hints: List<String>, instructions: String?): String =
        string(call { native.rewriteSystemPrompt(lang.orEmpty(), encode(STRINGS, hints), instructions.orEmpty()) })

    override fun userMessage(task: LlmTask, text: String): String =
        string(call { native.userMessage(task.wire, text) })

    override fun validate(task: LlmTask, input: String, output: String): ValidationResult =
        decode(ValidationDto.serializer(), call { native.validate(task.wire, input, output) }).toModel()

    override fun sanitize(output: String, raw: String): String =
        string(call { native.sanitize(output, raw) })

    override fun registries(): Registries =
        decode(RegistriesDto.serializer(), call { native.registries() }).toModel()

    override fun defaultConfig(): OtConfig =
        decode(OtConfig.serializer(), call { native.defaultConfigJson() })

    override fun version(): String = string(call { native.version() })

    // ---- core/dictview.rs ---------------------------------------------------------------------------------------

    override fun dictAddWords(existing: List<String>, input: String): DictAddResult =
        decode(DictAddDto.serializer(), call { native.dictAddWords(encode(STRINGS, existing), input) }).toModel()

    override fun dictFilter(words: List<String>, query: String): List<Int> =
        decode(INTS, call { native.dictFilter(encode(STRINGS, words), query) })

    override fun dictBudget(cfg: OtConfig): DictBudget =
        decode(DictBudgetDto.serializer(), call { native.dictBudget(cfg.toCoreJson()) }).toModel()

    override fun dictParseImport(text: String): DictImport =
        decode(DictImportDto.serializer(), call { native.dictParseImport(text) }).toModel()

    override fun dictExportWords(words: List<String>): String =
        string(call { native.dictExportWords(encode(STRINGS, words)) })

    override fun dictExportSnippets(snippets: List<Snippet>): String =
        string(call { native.dictExportSnippets(encode(SNIPPETS, snippets)) })

    override fun dictMergeSnippets(list: List<Snippet>, incoming: List<Snippet>): DictMerge =
        decode(DictMergeDto.serializer(), call { native.dictMergeSnippets(encode(SNIPPETS, list), encode(SNIPPETS, incoming)) }).toModel()

    override fun dictTriggerTaken(snippets: List<Snippet>, skipIndex: Int, trigger: String): Boolean =
        bool(call { native.dictTriggerTaken(encode(SNIPPETS, snippets), skipIndex, trigger) })

    // ---- envelope ------------------------------------------------------------------------------------------------

    /**
     * Runs one native call and returns the envelope's `value`. The block is typed `String?` on purpose: a JNI function
     * that could not build its Java string returns null, which Kotlin's non-null return type does not check.
     */
    private inline fun call(block: () -> String?): JsonElement {
        if (!nativeLoaded) throw CoreException(UNAVAILABLE)
        val reply: String? = try {
            block()
        } catch (e: CoreException) {
            throw e
        } catch (e: LinkageError) {
            // The library is not (or no longer) usable: stop trying.
            markUnavailable()
            throw CoreException(UNAVAILABLE)
        } catch (e: Exception) {
            // Class name only: an exception message could quote an argument.
            throw CoreException("native text core call failed (${e.javaClass.simpleName})")
        }
        return unwrap(reply)
    }

    private fun unwrap(reply: String?): JsonElement {
        if (reply == null) throw CoreException("native text core returned null")
        val envelope = try {
            CoreJson.json.parseToJsonElement(reply) as? JsonObject
        } catch (e: kotlinx.serialization.SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        } ?: throw CoreException("native text core returned a malformed reply")
        val ok = bool(envelope["ok"] ?: malformed())
        if (!ok) {
            val message = (envelope["error"] as? JsonPrimitive)?.contentOrNull
            throw CoreException(if (message.isNullOrBlank()) "native text core failed" else message)
        }
        return envelope["value"] ?: JsonNull
    }

    private fun string(value: JsonElement): String {
        val p = value as? JsonPrimitive
        if (p == null || !p.isString) malformed()
        return p.content
    }

    /** A JSON boolean, not the string "true". */
    private fun bool(value: JsonElement): Boolean {
        val p = value as? JsonPrimitive
        if (p == null || p.isString) malformed()
        return p.booleanOrNull ?: malformed()
    }

    /** A JSON number, not the string "3". */
    private fun number(value: JsonElement): Int {
        val p = value as? JsonPrimitive
        if (p == null || p.isString) malformed()
        return p.intOrNull ?: malformed()
    }

    private fun <T> decode(serializer: KSerializer<T>, value: JsonElement): T = try {
        CoreJson.json.decodeFromJsonElement(serializer, value)
    } catch (e: kotlinx.serialization.SerializationException) {
        malformed()
    } catch (e: IllegalArgumentException) {
        malformed()
    }

    private fun malformed(): Nothing = throw CoreException("native text core returned an unexpected value")

    private fun <T> encode(serializer: KSerializer<T>, value: T): String = CoreJson.json.encodeToString(serializer, value)

    companion object {
        @Volatile
        private var nativeLoaded = true

        private const val UNAVAILABLE = "native text core is unavailable"

        /** `speechMs < 0` means "unknown" to the bridge (no hallucination guard). */
        private const val UNKNOWN_SPEECH_MS = -1L

        private val STRINGS: KSerializer<List<String>> = ListSerializer(String.serializer())
        private val INTS: KSerializer<List<Int>> = ListSerializer(Int.serializer())
        private val SNIPPETS: KSerializer<List<Snippet>> = ListSerializer(Snippet.serializer())

        /** Called by `OpenTalkApp` when `System.loadLibrary` failed. */
        fun markUnavailable() {
            nativeLoaded = false
        }

        /** Test support: the flag is process-wide, so a test that marks the core unavailable must restore it. */
        internal fun resetAvailability() {
            nativeLoaded = true
        }
    }
}
