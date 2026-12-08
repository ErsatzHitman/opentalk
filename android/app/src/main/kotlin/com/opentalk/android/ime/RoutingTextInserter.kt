package com.opentalk.android.ime

import com.opentalk.android.access.SmartSpacing
import com.opentalk.android.api.TextInserter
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
}

/**
 * Inserts through the voice keyboard when it is on screen (an input method types directly, no accessibility
 * needed), else through [fallback] (the accessibility inserter, which copies when it is off).
 */
class RoutingTextInserter(private val keyboard: KeyboardTarget, private val fallback: TextInserter) : TextInserter {
    override suspend fun insert(text: String, opts: InsertOptions): InsertResult {
        if (keyboard.isActive()) {
            val payload = if (opts.smartSpacing) SmartSpacing.apply(text) else text
            if (keyboard.commit(payload)) {
                return InsertResult.Inserted(keyboard.packageName(), InsertResult.Inserted.Method.COMMIT)
            }
        }
        return fallback.insert(text, opts)
    }
}
