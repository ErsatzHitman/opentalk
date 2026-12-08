package com.opentalk.android.access

import android.text.SpannableStringBuilder

/**
 * `SpannableStringBuilder` merge that keeps the spans of the existing field content (mentions, links, emoji):
 * handing a plain `String` to `ACTION_SET_TEXT` would flatten them. Spans entirely outside the [TextMerge.Range]
 * survive unchanged (spans after it are shifted). Spans that lie entirely INSIDE a replaced selection are removed
 * explicitly: left alone, the framework lets an exclusive span that was exactly replaced grow over the new text, so
 * dictating over a selected mention or link would turn the dictation into one. Spans that merely overlap or enclose
 * the range (a bold run, a partly selected link) are kept, as when typing.
 */
object SpannableMerge {
    fun merge(current: CharSequence, range: TextMerge.Range, insert: String): CharSequence {
        val builder = SpannableStringBuilder(current)
        if (range.end > range.start) {
            for (span in builder.getSpans(range.start, range.end, Any::class.java)) {
                if (builder.getSpanStart(span) >= range.start && builder.getSpanEnd(span) <= range.end) builder.removeSpan(span)
            }
        }
        return builder.replace(range.start, range.end, insert)
    }
}
