package com.opentalk.android.access

/**
 * Pure `String` math for the SET_TEXT insert (PLAN 8.3 step 5): selection normalisation, code-point snapping and the
 * resulting caret. Works on [CharSequence] so the same code serves plain and spanned node text. All indexes are UTF-16.
 */
object TextMerge {
    /** A normalised selection: `0 <= start <= end <= length`, neither inside a surrogate pair. */
    data class Range(val start: Int, val end: Int)

    /** The node's text after the insert replaced [Range] with `insert`, and where the caret belongs. */
    data class Merged(val text: String, val caret: Int)

    /**
     * Turns the raw `textSelectionStart/End` of a node into a usable range over [text]. A negative index (no selection or
     * no caret) means "at the end"; a reversed selection is swapped; both ends are clamped to the text and snapped
     * BACKWARD to a code-point boundary so a surrogate pair is never split (a collapsed caret therefore stays collapsed).
     */
    fun normalizeSelection(text: CharSequence, rawStart: Int, rawEnd: Int): Range {
        val length = text.length
        val a = if (rawStart < 0) length else rawStart.coerceAtMost(length)
        val b = if (rawEnd < 0) length else rawEnd.coerceAtMost(length)
        val lo = snapToBoundary(text, minOf(a, b))
        val hi = snapToBoundary(text, maxOf(a, b))
        return Range(lo, hi)
    }

    /** Moves [index] back by one when it sits between a high and a low surrogate. */
    fun snapToBoundary(text: CharSequence, index: Int): Int {
        if (index <= 0 || index >= text.length) return index.coerceIn(0, text.length)
        return if (Character.isLowSurrogate(text[index]) && Character.isHighSurrogate(text[index - 1])) index - 1 else index
    }

    /** Caret position (UTF-16) right after text of [insertLength] that replaced [range]. */
    fun caretAfter(range: Range, insertLength: Int): Int = range.start + insertLength

    /** Plain-`String` merge, the reference for [SpannableMerge] (which keeps spans). */
    fun merge(current: CharSequence, range: Range, insert: String): Merged {
        val out = StringBuilder(current.length - (range.end - range.start) + insert.length)
        out.append(current, 0, range.start).append(insert).append(current, range.end, current.length)
        return Merged(out.toString(), caretAfter(range, insert.length))
    }
}
