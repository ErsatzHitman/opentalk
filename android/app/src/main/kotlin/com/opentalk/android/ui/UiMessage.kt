package com.opentalk.android.ui

import android.content.Context
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes

/**
 * A one-shot message a view model asks the screen to show (snackbar). It carries resource ids, not text, so view
 * models stay free of `Context` and the strings stay in `strings_ui.xml`.
 */
sealed interface UiMessage {
    data class Text(@StringRes val id: Int, val args: List<Any> = emptyList()) : UiMessage
    data class Quantity(@PluralsRes val id: Int, val count: Int, val args: List<Any> = listOf(count)) : UiMessage

    /** A template whose `%1$s`, `%2$s`... are filled with the resolved [parts] (for sentences that join two counted nouns). */
    data class Joined(@StringRes val id: Int, val parts: List<UiMessage>) : UiMessage
}

fun UiMessage.resolve(context: Context): String = when (this) {
    is UiMessage.Text -> context.getString(id, *args.toTypedArray())
    is UiMessage.Quantity -> context.resources.getQuantityString(id, count, *args.toTypedArray())
    is UiMessage.Joined -> context.getString(id, *parts.map { it.resolve(context) }.toTypedArray())
}
