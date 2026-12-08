package com.opentalk.android.api

import com.opentalk.android.model.InsertOptions
import com.opentalk.android.model.InsertResult
import com.opentalk.android.model.TargetApp
import kotlinx.coroutines.flow.StateFlow

interface TargetTracker {
    /** Last known foreground app + focused editable (own package / systemui / IME excluded). */
    val target: StateFlow<TargetApp?>

    /** Synchronous best effort. */
    fun snapshot(): TargetApp?
}

interface TextInserter {
    suspend fun insert(text: String, opts: InsertOptions): InsertResult
}

interface ClipboardWriter {
    fun setText(text: String, sensitive: Boolean): Boolean

    /**
     * Removes the clip this writer put there, shortly after the target app took it (a paste insert with "keep in
     * clipboard" off must not leave the dictation on the clipboard). Skipped when something else replaced the clip in the
     * meantime. Best effort; the default does nothing.
     */
    fun clearOwn() {}
}

interface AppIconProvider {
    suspend fun icon(packageName: String, sizePx: Int): android.graphics.Bitmap?
    fun label(packageName: String): String?
}
