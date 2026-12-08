package com.opentalk.android.ui.history

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.opentalk.android.R
import com.opentalk.android.api.Registries
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.InsertOptions
import com.opentalk.android.model.InsertResult
import com.opentalk.android.model.OtConfig
import com.opentalk.android.ui.UiDeps
import com.opentalk.android.ui.UiMessage
import com.opentalk.android.ui.guardedStorage
import com.opentalk.android.util.OtLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal fun loadRegistries(deps: UiDeps, tag: String): Registries = try {
    deps.core.registries()
} catch (e: Exception) {
    OtLog.w(tag, "registries unavailable")
    Registries(emptyList(), emptyList())
}

/** Copy [text] and say so; shared by the list and the entry page. */
internal fun UiDeps.copyToClipboard(text: String, say: (UiMessage) -> Unit) {
    val ok = clipboard.setText(text.trim(), sensitive = true) // dictated text: keep the system clipboard preview and keyboard strip from showing it
    say(UiMessage.Text(if (ok) R.string.ui_hist_copied else R.string.ui_hist_copy_failed))
}

data class HistoryUiState(
    val rows: List<HistoryRow> = emptyList(),
    val statsLine: String = "",
    val query: String = "",
    val showDiscarded: Boolean = false,
    val historyEnabled: Boolean = true,
    val canLoadOlder: Boolean = false,
    val loading: Boolean = true,
    val hasAnyEntries: Boolean = false,
)

@OptIn(ExperimentalCoroutinesApi::class)
class HistoryViewModel(private val deps: UiDeps) : ViewModel() {
    private val registries = loadRegistries(deps, TAG)
    private val query = MutableStateFlow("")
    private val showDiscarded = MutableStateFlow(false)
    private val limit = MutableStateFlow(HistoryLogic.PAGE)
    private val mutableMessages = MutableSharedFlow<UiMessage>(extraBufferCapacity = 8)

    val messages: SharedFlow<UiMessage> = mutableMessages

    /** What the store returned for the current query / page (before the discarded filter). */
    private val loaded: StateFlow<Loaded> = combine(query, showDiscarded, limit) { q, d, l -> Triple(q, d, l) }
        .flatMapLatest { (q, d, l) ->
            deps.history.changes.onStart { emit(Unit) }.mapLatest {
                if (q.isNotBlank()) delay(SEARCH_DEBOUNCE_MS)
                // A read error (unreadable file) shows an empty list instead of killing the process.
                val entries = try {
                    if (q.isBlank()) deps.history.load(l) else deps.history.search(q, d, HistoryLogic.MAX_LOADED)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    OtLog.w(TAG, "history unreadable: ${e.javaClass.simpleName}")
                    emptyList()
                }
                Loaded(entries, q, d, l)
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, Loaded(emptyList(), "", false, HistoryLogic.PAGE, loading = true))

    val state: StateFlow<HistoryUiState> = combine(loaded, deps.config.config, query, showDiscarded) { l, cfg, q, d ->
        build(l, cfg, q, d)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, HistoryUiState(historyEnabled = deps.config.snapshot().historyEnabled))

    private data class Loaded(
        val entries: List<HistoryEntry>,
        val query: String,
        val showDiscarded: Boolean,
        val limit: Int,
        val loading: Boolean = false,
    )

    private fun build(l: Loaded, cfg: OtConfig, q: String, d: Boolean): HistoryUiState {
        val shown = HistoryLogic.visible(l.entries, q, d)
        return HistoryUiState(
            rows = HistoryLogic.rows(shown, deps.clock.nowMs(), deps.offsetOf, registries),
            statsLine = HistoryLogic.statsLine(shown),
            query = q,
            showDiscarded = d,
            historyEnabled = cfg.historyEnabled,
            canLoadOlder = q.isBlank() && HistoryLogic.canLoadOlder(l.entries.size, l.limit),
            loading = l.loading || l.query != q || (q.isNotBlank() && l.showDiscarded != d),
            hasAnyEntries = l.entries.isNotEmpty(),
        )
    }

    fun setQuery(q: String) {
        query.value = q
    }

    fun setShowDiscarded(on: Boolean) {
        showDiscarded.value = on
    }

    fun loadOlder() {
        limit.value = (limit.value + HistoryLogic.PAGE).coerceAtMost(HistoryLogic.MAX_LOADED)
    }

    fun copy(entry: HistoryEntry) = deps.copyToClipboard(entry.text) { mutableMessages.tryEmit(it) }

    fun clearAll() {
        viewModelScope.launch {
            val done = guardedStorage(TAG, { mutableMessages.tryEmit(UiMessage.Text(R.string.ui_err_history_clear)) }) {
                deps.history.clear()
                true
            }
            if (done == true) mutableMessages.tryEmit(UiMessage.Text(R.string.ui_hist_cleared))
        }
    }

    private companion object {
        const val TAG = "HistoryViewModel"
        const val SEARCH_DEBOUNCE_MS = 150L
    }
}

data class HistoryEntryUiState(
    val loaded: Boolean = false,
    val entry: HistoryEntry? = null,
    val whenFull: String = "",
    val meta: String = "",
    val retry: RetryAction? = null,
)

class HistoryEntryViewModel(private val deps: UiDeps, private val entryId: Long) : ViewModel() {
    private val registries = loadRegistries(deps, TAG)
    private val mutableMessages = MutableSharedFlow<UiMessage>(extraBufferCapacity = 8)
    private val mutableDeleted = MutableSharedFlow<UiMessage>(extraBufferCapacity = 1)

    val messages: SharedFlow<UiMessage> = mutableMessages

    /**
     * Emits once after the entry was deleted or a retry started, so the screen can go back. It carries the confirmation:
     * this screen's snackbar goes away with the screen, so the host shows it as a system toast on the page it returns to.
     */
    val finished: SharedFlow<UiMessage> = mutableDeleted

    @OptIn(ExperimentalCoroutinesApi::class)
    private val entry: StateFlow<Pair<Boolean, HistoryEntry?>> = deps.history.changes
        .onStart { emit(Unit) }
        .flatMapLatest {
            flow {
                val found = try {
                    deps.history.find(entryId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    OtLog.w(TAG, "history unreadable: ${e.javaClass.simpleName}")
                    null
                }
                emit(true to found)
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false to null)

    val state: StateFlow<HistoryEntryUiState> = combine(entry, deps.controller.retryInfo) { (loaded, e), info ->
        HistoryEntryUiState(
            loaded = loaded,
            entry = e,
            whenFull = e?.let { TimeFormat.full(it.ts, deps.offsetOf(it.ts)) }.orEmpty(),
            meta = e?.let { com.opentalk.android.data.HistoryQuery.metaLine(it, registries) }.orEmpty(),
            retry = e?.let { HistoryLogic.retryAction(it, info) },
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, HistoryEntryUiState())

    private fun say(m: UiMessage) {
        mutableMessages.tryEmit(m)
    }

    fun copyText() = state.value.entry?.let { deps.copyToClipboard(it.text, ::say) }
    fun copyRaw() = state.value.entry?.let { deps.copyToClipboard(it.raw, ::say) }
    fun copyOriginal() = state.value.entry?.original?.let { deps.copyToClipboard(it, ::say) }

    /**
     * Inserts the text at the cursor of the last focused field when possible, otherwise copies it. The app itself is
     * in the foreground here, so the insertion usually falls back to the clipboard; the message says which happened.
     */
    fun reinsert() {
        val text = state.value.entry?.text?.trim().orEmpty()
        if (text.isEmpty()) return
        viewModelScope.launch {
            val cfg = deps.config.snapshot()
            val result = try {
                deps.inserter.insert(text, InsertOptions(cfg.smartSpacing, cfg.keepInClipboard, deps.targets.snapshot()))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                OtLog.w(TAG, "re-insert failed: ${e.javaClass.simpleName}")
                InsertResult.ClipboardFailed
            }
            say(
                UiMessage.Text(
                    when (result) {
                        is InsertResult.Inserted -> R.string.ui_hist_inserted
                        is InsertResult.CopiedOnly -> R.string.ui_hist_copied
                        InsertResult.ClipboardFailed -> R.string.ui_hist_copy_failed
                    },
                ),
            )
        }
    }

    /** "Retry transcription" / "Recover recording": only while the retry slot holds this row. */
    fun retry() {
        val e = state.value.entry ?: return
        if (HistoryLogic.retryAction(e, deps.controller.retryInfo.value) == null) return
        if (deps.controller.retryEntry(e.id)) {
            mutableDeleted.tryEmit(UiMessage.Text(R.string.ui_hist_retrying))
        } else {
            say(UiMessage.Text(R.string.ui_hist_retry_unavailable))
        }
    }

    fun delete() {
        viewModelScope.launch {
            val done = guardedStorage(TAG, { mutableMessages.tryEmit(UiMessage.Text(R.string.ui_err_history_delete)) }) {
                deps.history.delete(entryId)
                true
            }
            if (done == true) mutableDeleted.tryEmit(UiMessage.Text(R.string.ui_hist_deleted))
        }
    }

    private companion object {
        const val TAG = "HistoryEntryViewModel"
    }
}
