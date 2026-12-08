package com.opentalk.android.ime

import com.opentalk.android.access.SmartSpacing
import com.opentalk.android.api.TextInserter
import com.opentalk.android.model.CopyReason
import com.opentalk.android.model.InsertOptions
import com.opentalk.android.model.InsertResult

/** The field the OpenTalk voice keyboard is typing into, while the keyboard is on screen. */
interface KeyboardTarget {
    /** The keyboard is shown in a non-password field and can commit text. */
    fun isActive(): Boolean

    /** Commits [text] at the cursor; false when the field went away. */
    suspend fun commit(text: String): Boolean

    /** Package of the app that owns the field, when Android says. */
    fun packageName(): String?

    /** The voice keyboard is the selected input method, even if it is not on screen right now. */
    fun isCurrent(): Boolean = false

    /** Keeps [text] to type when the keyboard is next shown in a field (a dictation from the Android bubble's panel). */
    fun stash(text: String, nowMs: Long) {}
}

/**
 * Inserts through the voice keyboard when it is on screen (an input method types directly, no accessibility
 * needed), else through [fallback] (the accessibility inserter, which copies when it is off).
 */
class RoutingTextInserter(
    private val keyboard: KeyboardTarget,
    private val fallback: TextInserter,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val request: () -> SpeechRequest? = { SpeechRequests.active },
) : TextInserter {
    override suspend fun insert(text: String, opts: InsertOptions): InsertResult {
        // Another app asked for speech input (its mic button): the text goes back to it, not into a field or the clipboard.
        request()?.let { req ->
            req.deliver(text)
            return InsertResult.Inserted(req.callerPackage, InsertResult.Inserted.Method.RESULT)
        }
        val payload = if (opts.smartSpacing) SmartSpacing.apply(text) else text
        if (keyboard.isActive()) {
            if (keyboard.commit(payload)) {
                return InsertResult.Inserted(keyboard.packageName(), InsertResult.Inserted.Method.COMMIT)
            }
        }
        val result = fallback.insert(text, opts)
        // Only copied (no field in front, e.g. the Android bubble's panel was open): the keyboard types it on return.
        // Never for a sensitive field or a failed insert: only when there was no field to type into at all.
        val noField = result is InsertResult.CopiedOnly &&
            (result.reason == CopyReason.SERVICE_DISABLED || result.reason == CopyReason.NO_TEXT_FIELD)
        if (noField && keyboard.isCurrent()) keyboard.stash(payload, nowMs())
        return result
    }
}
