package com.opentalk.android.access

import com.opentalk.android.api.ClipboardWriter
import com.opentalk.android.api.TextInserter
import com.opentalk.android.model.CopyReason
import com.opentalk.android.model.InsertOptions
import com.opentalk.android.model.InsertResult

/** The insert algorithm of PLAN 8.3 (Package 7). The P0 stub only places the text on the clipboard. */
class AccessibilityTextInserter(private val clipboard: ClipboardWriter) : TextInserter {
    override suspend fun insert(text: String, opts: InsertOptions): InsertResult =
        if (clipboard.setText(text, sensitive = true)) InsertResult.CopiedOnly(CopyReason.INSERT_FAILED) else InsertResult.ClipboardFailed
}
