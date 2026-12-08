package com.opentalk.android.access

import com.opentalk.android.api.ClipboardWriter
import com.opentalk.android.api.TextInserter
import com.opentalk.android.model.CopyReason
import com.opentalk.android.model.InsertOptions
import com.opentalk.android.model.InsertResult
import com.opentalk.android.model.InsertResult.Inserted.Method
import com.opentalk.android.util.OtLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The insert algorithm of PLAN 8.3. Invariants:
 *  - a password node is never written to (the text goes to the clipboard, marked sensitive);
 *  - PASTE is never performed after a SET_TEXT that returned `true`: Chrome, Flutter and React Native apply SET_TEXT
 *    asynchronously, so a PASTE after an unverified SET_TEXT could insert the dictation twice;
 *  - the dictated text and the node's text never reach a log call.
 *
 * Only [clipboard] is part of the frozen constructor; the other parameters default to the real service and exist so
 * tests can drive the algorithm with fake nodes.
 */
class AccessibilityTextInserter(
    private val clipboard: ClipboardWriter,
    private val source: NodeSource = BridgeNodeSource,
    private val memory: InsertMethodMemory = InsertMethodMemory(),
    /** Context for the blocking binder calls (the controller may call from any dispatcher); tests pass [EmptyCoroutineContext]. */
    private val callContext: CoroutineContext = Dispatchers.Default,
    private val generation: () -> Long = AccessibilityBridge::connectionGeneration,
) : TextInserter {
    @Volatile
    private var seenGeneration = generation()

    override suspend fun insert(text: String, opts: InsertOptions): InsertResult = withContext(callContext) {
        syncMemoryWithConnection()
        // 1. Service not connected: nothing to insert into.
        if (!source.isConnected()) return@withContext copyOnly(text, CopyReason.SERVICE_DISABLED)
        // 2. Smart spacing (only the text that goes INTO a field; the plain copy fallbacks keep the dictation as spoken).
        val payload = if (opts.smartSpacing) SmartSpacing.apply(text) else text
        // 3. Focused input node of the app underneath the overlay.
        val focused = source.focusedInput() ?: return@withContext copyOnly(text, CopyReason.NO_TEXT_FIELD)
        try {
            insertInto(focused, text, payload, opts)
        } finally {
            focused.ops.release()
        }
    }

    private suspend fun insertInto(focused: FocusedInput, rawText: String, payload: String, opts: InsertOptions): InsertResult {
        val node = focused.ops
        val pkg = focused.packageName ?: opts.target?.packageName
        if (!node.isEditable()) return copyOnly(rawText, CopyReason.NO_TEXT_FIELD)
        if (node.isPassword()) return copyOnly(rawText, CopyReason.SENSITIVE_FIELD)

        // 4. Method order. keepInClipboard forces PASTE first and puts the clipboard in place before anything else.
        var clipboardHolds = false
        var clipboardFailed = false
        val order: List<Method>
        if (opts.keepInClipboard) {
            order = InsertMethodMemory.PASTE_FIRST
            clipboardHolds = clipboard.setText(payload, sensitive = true)
            clipboardFailed = !clipboardHolds
        } else {
            order = memory.preferred(pkg)
        }

        for (method in order) {
            when (method) {
                Method.SET_TEXT -> when (trySetText(node, payload)) {
                    SetTextOutcome.VERIFIED -> {
                        memory.remember(pkg, Method.SET_TEXT)
                        OtLog.d(TAG, "inserted by SET_TEXT in $pkg")
                        return InsertResult.Inserted(pkg, Method.SET_TEXT)
                    }
                    SetTextOutcome.UNVERIFIED -> {
                        // The app said yes but nothing changed within the poll window: it may still apply the text. Never PASTE.
                        OtLog.d(TAG, "SET_TEXT unverified in $pkg")
                        val copied = clipboardHolds || clipboard.setText(rawText, sensitive = true)
                        return if (copied) InsertResult.CopiedOnly(CopyReason.INSERT_UNVERIFIED) else InsertResult.ClipboardFailed
                    }
                    SetTextOutcome.NOT_APPLIED -> Unit
                }
                Method.PASTE -> {
                    if (!clipboardHolds) {
                        clipboardHolds = clipboard.setText(payload, sensitive = true)
                        clipboardFailed = !clipboardHolds
                    }
                    // Pasting without our text on the clipboard would insert whatever was there before.
                    if (clipboardHolds && node.paste()) {
                        if (!opts.keepInClipboard) {
                            memory.remember(pkg, Method.PASTE)
                            clipboard.clearOwn() // the text is in the field now: do not leave the dictation on the clipboard
                        }
                        OtLog.d(TAG, "inserted by PASTE in $pkg")
                        return InsertResult.Inserted(pkg, Method.PASTE)
                    }
                }
                Method.COMMIT, Method.RESULT -> Unit // the keyboard's and the speech-request's methods, never in an accessibility order
            }
        }
        OtLog.d(TAG, "no insert method worked in $pkg")
        return if (clipboardFailed) InsertResult.ClipboardFailed else copyOnly(rawText, CopyReason.INSERT_FAILED)
    }

    private enum class SetTextOutcome { VERIFIED, UNVERIFIED, NOT_APPLIED }

    /** PLAN 8.3 step 5. */
    private suspend fun trySetText(node: NodeOps, payload: String): SetTextOutcome {
        val before = node.text()?.toString().orEmpty()
        val current = NodeSafety.effectiveText(node.text(), node.isShowingHint())
        if (NodeSafety.isTooLarge(current)) return SetTextOutcome.NOT_APPLIED
        val range = if (node.isShowingHint()) {
            TextMerge.Range(0, 0)
        } else {
            val sel = node.selection()
            TextMerge.normalizeSelection(current, sel.start, sel.end)
        }
        val merged = SpannableMerge.merge(current, range, payload)
        if (!node.setText(merged)) return SetTextOutcome.NOT_APPLIED // the app did nothing: the next method may run
        val caret = TextMerge.caretAfter(range, payload.length)
        node.setSelection(caret)
        if (!awaitChange(node, before)) return SetTextOutcome.UNVERIFIED
        // The app may have transformed or clamped what we sent: keep the caret inside the final text.
        val finalLength = node.text()?.length ?: caret
        if (finalLength < caret) node.setSelection(finalLength)
        return SetTextOutcome.VERIFIED
    }

    /** Polls every [POLL_INTERVAL_MS] for up to [POLL_WINDOW_MS]; a node whose text differs from [before] counts as changed. */
    private suspend fun awaitChange(node: NodeOps, before: String): Boolean {
        var waited = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            node.refresh()
            if (node.text()?.toString().orEmpty() != before) return true
            if (waited >= POLL_WINDOW_MS) return false
            delay(POLL_INTERVAL_MS)
            waited += POLL_INTERVAL_MS
        }
    }

    /** Puts [text] on the clipboard (sensitive) and reports why it was not inserted. */
    private fun copyOnly(text: String, reason: CopyReason): InsertResult =
        if (clipboard.setText(text, sensitive = true)) InsertResult.CopiedOnly(reason) else InsertResult.ClipboardFailed

    /** The per-package memory is only valid for one service connection. */
    private fun syncMemoryWithConnection() {
        val now = generation()
        if (now != seenGeneration) {
            seenGeneration = now
            memory.clear()
        }
    }

    companion object {
        const val POLL_INTERVAL_MS = 25L
        const val POLL_WINDOW_MS = 250L
        private const val TAG = "OtAccess"
    }
}
