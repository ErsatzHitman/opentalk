package com.opentalk.android.ui.dictionary

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.opentalk.android.R
import com.opentalk.android.api.CoreException
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.Snippet
import com.opentalk.android.ui.ConfigEditor
import com.opentalk.android.ui.UiDeps
import com.opentalk.android.ui.UiMessage
import com.opentalk.android.util.OtLog
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Inline error under the word field. */
enum class DictionaryError { ALREADY_ONE, ALREADY_MANY }

data class DictionaryUiState(
    val words: List<String> = emptyList(),
    /** Indexes into [words] that match the filter. */
    val visible: List<Int> = emptyList(),
    val showFilter: Boolean = false,
    val filter: String = "",
    /** `DictBudget.warning`, verbatim; null when there is nothing to warn about. */
    val budgetWarning: String? = null,
    val editingIndex: Int? = null,
    val error: DictionaryError? = null,
    val snippetCount: Int = 0,
    val coreAvailable: Boolean = true,
)

data class SnippetsUiState(val snippets: List<Snippet> = emptyList(), val coreAvailable: Boolean = true)

/** The state behind the Dictionary, Snippets and Snippet editor screens (they share the same two config lists). */
class DictionaryViewModel(private val deps: UiDeps) : ViewModel() {
    private val logic = DictionaryLogic(deps.core)
    private val filter = MutableStateFlow("")
    private val editing = MutableStateFlow<Int?>(null)
    private val error = MutableStateFlow<DictionaryError?>(null)
    private val mutableMessages = MutableSharedFlow<UiMessage>(extraBufferCapacity = 8)

    val messages: SharedFlow<UiMessage> = mutableMessages

    val state: StateFlow<DictionaryUiState> = combine(deps.config.config, filter, editing, error) { cfg, q, edit, err ->
        build(cfg, q, edit, err)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, build(deps.config.snapshot(), "", null, null))

    val snippets: StateFlow<SnippetsUiState> = combine(deps.config.config, error) { cfg, _ ->
        SnippetsUiState(cfg.snippets, deps.core.available)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, SnippetsUiState(deps.config.snapshot().snippets, deps.core.available))

    private fun build(cfg: OtConfig, query: String, edit: Int?, err: DictionaryError?): DictionaryUiState {
        val words = cfg.dictionary
        val (visible, warning) = try {
            logic.visible(words, query) to logic.budget(cfg).warning
        } catch (e: CoreException) {
            OtLog.w(TAG, "dictionary core call failed")
            words.indices.toList() to null
        }
        return DictionaryUiState(
            words = words,
            visible = visible,
            showFilter = logic.showFilter(words),
            filter = query,
            budgetWarning = warning,
            editingIndex = edit?.takeIf { it in words.indices },
            error = err,
            snippetCount = cfg.snippets.size,
            coreAvailable = deps.core.available,
        )
    }

    private fun say(message: UiMessage) {
        mutableMessages.tryEmit(message)
    }

    // One ordered worker: the writes of a screen are applied in call order, each to the config the previous one produced.
    private val editor = ConfigEditor(viewModelScope, deps.config, TAG)

    private fun write(transform: (OtConfig) -> OtConfig) = editor.edit(transform)

    private inline fun <T> guarded(block: () -> T): T? = try {
        block()
    } catch (e: CoreException) {
        OtLog.w(TAG, "core call failed")
        say(UiMessage.Text(R.string.ui_core_unavailable))
        null
    }

    fun setFilter(query: String) {
        filter.value = query
    }

    fun startEditing(index: Int) {
        editing.value = index
        error.value = null
    }

    fun cancelEditing() {
        editing.value = null
        error.value = null
    }

    fun clearError() {
        error.value = null
    }

    /**
     * Adds the typed words, or (while editing) replaces the edited one. Returns true when the input field should
     * be cleared.
     */
    fun submit(input: String): Boolean {
        val cfg = deps.config.snapshot()
        val index = editing.value
        if (index != null) {
            val outcome = guarded { logic.edit(cfg.dictionary, index, input) } ?: return false
            return when (outcome) {
                is DictionaryLogic.EditOutcome.Updated -> {
                    // The list is recomputed on the config as it is when the write lands: the snapshot above may not include a
                    // write that is still in flight, and writing its result back would drop that one.
                    write { cfg -> (logic.edit(cfg.dictionary, index, input) as? DictionaryLogic.EditOutcome.Updated)?.let { cfg.copy(dictionary = it.words) } ?: cfg }
                    editing.value = null
                    error.value = null
                    if (outcome.added > 0) say(UiMessage.Quantity(R.plurals.ui_dict_updated_added, outcome.added))
                    true
                }
                DictionaryLogic.EditOutcome.Duplicate -> {
                    error.value = DictionaryError.ALREADY_ONE
                    false
                }
                DictionaryLogic.EditOutcome.Cancelled -> {
                    editing.value = null
                    error.value = null
                    true
                }
            }
        }
        val outcome = guarded { logic.add(cfg.dictionary, input) } ?: return false
        return when (outcome) {
            is DictionaryLogic.AddOutcome.Added -> {
                write { cfg -> (logic.add(cfg.dictionary, input) as? DictionaryLogic.AddOutcome.Added)?.let { cfg.copy(dictionary = it.words) } ?: cfg }
                error.value = null
                say(UiMessage.Quantity(R.plurals.ui_dict_added, outcome.added))
                true
            }
            is DictionaryLogic.AddOutcome.AlreadyThere -> {
                error.value = if (outcome.many) DictionaryError.ALREADY_MANY else DictionaryError.ALREADY_ONE
                false
            }
            DictionaryLogic.AddOutcome.Empty -> false
        }
    }

    fun deleteWord(index: Int) {
        write { it.copy(dictionary = logic.remove(it.dictionary, index)) }
        editing.value = null
    }

    fun clearWords() {
        write { it.copy(dictionary = emptyList()) }
        editing.value = null
        error.value = null
        say(UiMessage.Text(R.string.ui_dict_cleared))
    }

    fun exportWords() {
        val words = deps.config.snapshot().dictionary
        val json = guarded { logic.exportWords(words) } ?: return
        deps.clipboard.setText(json, sensitive = false)
        say(UiMessage.Quantity(R.plurals.ui_dict_exported, words.size))
    }

    fun exportSnippets() {
        val list = deps.config.snapshot().snippets
        val json = guarded { logic.exportSnippets(list) } ?: return
        deps.clipboard.setText(json, sensitive = false)
        say(UiMessage.Quantity(R.plurals.ui_snip_exported, list.size))
    }

    /** "Import from clipboard": words and snippets, one JSON array / object or plain text. */
    fun importFromClipboard() {
        val text = deps.clipboardReader.readText()
        if (text.isNullOrBlank()) {
            say(UiMessage.Text(R.string.ui_import_empty))
            return
        }
        if (text.length > MAX_IMPORT_CHARS) {
            say(UiMessage.Text(R.string.ui_import_too_big))
            return
        }
        viewModelScope.launch {
            // The merge runs inside the config transform, on the config as it is at write time, so an edit made while
            // the import was computed is merged with, not overwritten.
            var outcome: DictionaryLogic.ImportOutcome? = null
            var coreFailed = false
            deps.config.update { cfg ->
                val o = try {
                    logic.import(text, cfg)
                } catch (e: CoreException) {
                    coreFailed = true
                    return@update cfg
                }
                outcome = o
                if (o is DictionaryLogic.ImportOutcome.Imported) cfg.copy(dictionary = o.words, snippets = o.snippets) else cfg
            }
            if (coreFailed) {
                OtLog.w(TAG, "core call failed")
                say(UiMessage.Text(R.string.ui_core_unavailable))
                return@launch
            }
            when (val o = outcome) {
                null, DictionaryLogic.ImportOutcome.NoneFound -> say(UiMessage.Text(R.string.ui_import_none))
                DictionaryLogic.ImportOutcome.NothingNew -> say(UiMessage.Text(R.string.ui_import_nothing_new))
                is DictionaryLogic.ImportOutcome.Imported -> say(importedMessage(o))
            }
        }
    }

    private fun importedMessage(o: DictionaryLogic.ImportOutcome.Imported): UiMessage = when {
        o.addedWords > 0 && o.addedSnippets > 0 ->
            UiMessage.Joined(
                R.string.ui_import_both,
                listOf(
                    UiMessage.Quantity(R.plurals.ui_import_words_part, o.addedWords),
                    UiMessage.Quantity(R.plurals.ui_import_snippets_part, o.addedSnippets),
                ),
            )
        o.addedWords > 0 -> UiMessage.Quantity(R.plurals.ui_import_words, o.addedWords)
        else -> UiMessage.Quantity(R.plurals.ui_import_snippets, o.addedSnippets)
    }

    // ---- Snippets ----------------------------------------------------------------------------

    fun clearSnippets() {
        write { it.copy(snippets = emptyList()) }
        say(UiMessage.Text(R.string.ui_snip_cleared))
    }

    /** Live duplicate check for the editor. */
    fun triggerClash(index: Int?, trigger: String): Boolean =
        guarded { logic.clash(deps.config.snapshot().snippets, index, trigger) } ?: false

    /** Saves the snippet at [index] (null = new). Returns true when the editor should close. */
    fun saveSnippet(index: Int?, trigger: String, replacement: String): Boolean {
        val outcome = guarded { logic.saveSnippet(deps.config.snapshot().snippets, index, trigger, replacement) } ?: return false
        return when (outcome) {
            is DictionaryLogic.SnippetOutcome.Saved -> {
                write { cfg ->
                    (logic.saveSnippet(cfg.snippets, index, trigger, replacement) as? DictionaryLogic.SnippetOutcome.Saved)
                        ?.let { cfg.copy(snippets = it.snippets) } ?: cfg
                }
                true // the screen confirms with a toast: it is popped right away, a snackbar here would never be seen
            }
            DictionaryLogic.SnippetOutcome.Clash -> false
            DictionaryLogic.SnippetOutcome.Invalid -> false
        }
    }

    fun deleteSnippet(index: Int) {
        write { it.copy(snippets = logic.deleteSnippet(it.snippets, index)) }
    }

    private companion object {
        const val TAG = "DictionaryViewModel"

        /** Desktop refuses clipboard imports above 4 MB. */
        const val MAX_IMPORT_CHARS = 4 * 1024 * 1024
    }
}
