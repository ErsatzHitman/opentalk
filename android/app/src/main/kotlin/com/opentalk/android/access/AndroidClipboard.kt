package com.opentalk.android.access

import android.content.Context
import com.opentalk.android.api.ClipboardWriter

/** `ClipboardManager` writer marking the clip `EXTRA_IS_SENSITIVE` (Package 7). */
@Suppress("unused") // P0 stub: the context is used by Package 7
class AndroidClipboard(private val context: Context) : ClipboardWriter {
    override fun setText(text: String, sensitive: Boolean): Boolean = false
}
