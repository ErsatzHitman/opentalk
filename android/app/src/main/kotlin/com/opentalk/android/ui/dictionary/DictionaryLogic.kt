package com.opentalk.android.ui.dictionary

import com.opentalk.android.api.DictBudget
import com.opentalk.android.api.TextCore
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.Snippet

/**
 * Thin UI-state holder over `TextCore.dict*` (PLAN 16, Package 8). The rules (parsing, case-insensitive dedupe,
 * the budget and its banner text, import / export formats, snippet merging) live in the Rust core
 * (`core/dictview.rs`) and are tested there; this class only turns calls into outcomes the screens can show.
 * Every method may throw `CoreException` when the native library is unavailable; the view model reports it.
 */
class DictionaryLogic(private val core: TextCore) {
    sealed interface AddOutcome {
        /** [words] is the new list, [added] how many of the input words were new. */
        data class Added(val words: List<String>, val added: Int) : AddOutcome

        /** Everything typed was already there ([many] when several words were typed). */
        data class AlreadyThere(val many: Boolean) : AddOutcome

        /** Nothing to add (blank input). */
        data object Empty : AddOutcome
    }

    sealed interface EditOutcome {
        /** The edited word was replaced; [added] extra words typed after it were appended. */
        data class Updated(val words: List<String>, val added: Int) : EditOutcome

        /** Another entry already has that spelling. */
        data object Duplicate : EditOutcome

        /** The field was cleared: leave editing without a change. */
        data object Cancelled : EditOutcome
    }

    sealed interface ImportOutcome {
        data class Imported(val words: List<String>, val snippets: List<Snippet>, val addedWords: Int, val addedSnippets: Int) : ImportOutcome
        data object NothingNew : ImportOutcome
        data object NoneFound : ImportOutcome
    }

    sealed interface SnippetOutcome {
        data class Saved(val snippets: List<Snippet>) : SnippetOutcome

        /** Another snippet already uses that trigger. */
        data object Clash : SnippetOutcome

        /** Trigger or replacement is blank. */
        data object Invalid : SnippetOutcome
    }

    /** The filter box is offered from [FILTER_FROM] words on. */
    fun showFilter(words: List<String>): Boolean = words.size >= FILTER_FROM

    /** Indexes of the words to show for [query] (everything while the filter is hidden or blank). */
    fun visible(words: List<String>, query: String): List<Int> =
        if (!showFilter(words) || query.isBlank()) words.indices.toList() else core.dictFilter(words, query)

    /** The budget of the active provider; its `warning` is the banner text, shown verbatim. */
    fun budget(cfg: OtConfig): DictBudget = core.dictBudget(cfg)

    fun add(existing: List<String>, input: String): AddOutcome {
        val parsed = core.dictAddWords(emptyList(), input).words
        if (parsed.isEmpty()) return AddOutcome.Empty
        val result = core.dictAddWords(existing, input)
        return if (result.added == 0) AddOutcome.AlreadyThere(parsed.size > 1) else AddOutcome.Added(result.words, result.added)
    }

    fun edit(words: List<String>, index: Int, input: String): EditOutcome {
        if (index !in words.indices) return EditOutcome.Cancelled
        val parsed = core.dictAddWords(emptyList(), input).words
        if (parsed.isEmpty()) return EditOutcome.Cancelled
        val first = parsed.first()
        if (words.withIndex().any { (i, w) -> i != index && w.equals(first, ignoreCase = true) }) return EditOutcome.Duplicate
        val replaced = words.toMutableList().also { it[index] = first }
        val extra = parsed.drop(1)
        if (extra.isEmpty()) return EditOutcome.Updated(replaced, 0)
        val merged = core.dictAddWords(replaced, extra.joinToString("\n"))
        return EditOutcome.Updated(merged.words, merged.added)
    }

    fun remove(words: List<String>, index: Int): List<String> =
        if (index in words.indices) words.filterIndexed { i, _ -> i != index } else words

    /** Parses clipboard text (JSON array / object or plain text) and merges it into [cfg]. */
    fun import(text: String, cfg: OtConfig): ImportOutcome {
        val parsed = core.dictParseImport(text)
        if (parsed.words.isEmpty() && parsed.snippets.isEmpty()) return ImportOutcome.NoneFound
        val words = if (parsed.words.isEmpty()) null else core.dictAddWords(cfg.dictionary, parsed.words.joinToString("\n"))
        val merged = if (parsed.snippets.isEmpty()) null else core.dictMergeSnippets(cfg.snippets, parsed.snippets)
        val addedWords = words?.added ?: 0
        val addedSnippets = merged?.added ?: 0
        if (addedWords == 0 && addedSnippets == 0) return ImportOutcome.NothingNew
        return ImportOutcome.Imported(words?.words ?: cfg.dictionary, merged?.snippets ?: cfg.snippets, addedWords, addedSnippets)
    }

    fun exportWords(words: List<String>): String = core.dictExportWords(words)

    fun exportSnippets(snippets: List<Snippet>): String = core.dictExportSnippets(snippets)

    /** Adds ([index] == null) or replaces the snippet; the duplicate check is `dictTriggerTaken`. */
    fun saveSnippet(snippets: List<Snippet>, index: Int?, trigger: String, replacement: String): SnippetOutcome {
        val t = trigger.trim()
        if (t.isEmpty() || replacement.isEmpty()) return SnippetOutcome.Invalid
        if (core.dictTriggerTaken(snippets, index ?: NEW, t)) return SnippetOutcome.Clash
        val snippet = Snippet(t, replacement)
        val updated = if (index != null && index in snippets.indices) {
            snippets.mapIndexed { i, s -> if (i == index) snippet else s }
        } else {
            snippets + snippet
        }
        return SnippetOutcome.Saved(updated)
    }

    /** True when [trigger] collides with another snippet (live check while typing). */
    fun clash(snippets: List<Snippet>, index: Int?, trigger: String): Boolean =
        trigger.isNotBlank() && core.dictTriggerTaken(snippets, index ?: NEW, trigger.trim())

    fun deleteSnippet(snippets: List<Snippet>, index: Int): List<Snippet> =
        if (index in snippets.indices) snippets.filterIndexed { i, _ -> i != index } else snippets

    companion object {
        /** The filter box appears from this many words (PLAN 16). */
        const val FILTER_FROM = 8

        /** `skipIndex` of `dictTriggerTaken` for a snippet that is not in the list yet. */
        const val NEW = -1
    }
}
