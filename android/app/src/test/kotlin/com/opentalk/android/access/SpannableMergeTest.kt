package com.opentalk.android.access

import android.text.SpannableString
import android.text.Spanned
import android.text.style.ClickableSpan
import android.text.style.ImageSpan
import android.text.style.URLSpan
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SpannableMergeTest {
    private class MentionSpan : ClickableSpan() {
        override fun onClick(widget: View) {}
    }

    // "hi @ann see https://x.dev " + emoji + " ok"
    private val body = "hi @ann see https://x.dev 😀 ok"
    private val mentionAt = 3 to 7
    private val linkAt = 12 to 25
    private val emojiAt = 26 to 28

    private fun spanned(): Spanned {
        val drawable = android.graphics.drawable.ColorDrawable(0).apply { setBounds(0, 0, 4, 4) }
        return SpannableString(body).apply {
            setSpan(MentionSpan(), mentionAt.first, mentionAt.second, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(URLSpan("https://x.dev"), linkAt.first, linkAt.second, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ImageSpan(drawable), emojiAt.first, emojiAt.second, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private inline fun <reified T> Spanned.only(): T = getSpans(0, length, T::class.java).single()

    @Test
    fun spansBeforeAndAfterTheInsertionPointSurvive() {
        val current = spanned()
        val at = body.indexOf(" see")
        val merged = SpannableMerge.merge(current, TextMerge.Range(at, at), " there") as Spanned
        assertEquals(body.substring(0, at) + " there" + body.substring(at), merged.toString())

        val mention = merged.only<MentionSpan>()
        assertEquals(mentionAt, merged.getSpanStart(mention) to merged.getSpanEnd(mention)) // before: unchanged
        val shift = " there".length
        val link = merged.only<URLSpan>()
        assertEquals(linkAt.first + shift to linkAt.second + shift, merged.getSpanStart(link) to merged.getSpanEnd(link))
        val emoji = merged.only<ImageSpan>()
        assertEquals(emojiAt.first + shift to emojiAt.second + shift, merged.getSpanStart(emoji) to merged.getSpanEnd(emoji))
        assertEquals("https://x.dev", link.url)
    }

    @Test
    fun appendingAtTheEndKeepsEverySpan() {
        val current = spanned()
        val merged = SpannableMerge.merge(current, TextMerge.Range(body.length, body.length), " more ") as Spanned
        assertEquals(body + " more ", merged.toString())
        assertEquals(3, merged.getSpans(0, merged.length, Any::class.java).count { it is MentionSpan || it is URLSpan || it is ImageSpan })
    }

    @Test
    fun theSpanObjectsThemselvesAreCarriedOver() {
        val current = spanned()
        val original = current.only<MentionSpan>()
        val merged = SpannableMerge.merge(current, TextMerge.Range(body.length, body.length), "!") as Spanned
        assertSame(original, merged.only<MentionSpan>())
    }

    @Test
    fun replacingASelectionDropsOnlyTheSpansInsideIt() {
        val current = spanned()
        val merged = SpannableMerge.merge(current, TextMerge.Range(linkAt.first, linkAt.second), "the docs") as Spanned
        assertTrue(merged.getSpans(0, merged.length, URLSpan::class.java).isEmpty())
        assertEquals(1, merged.getSpans(0, merged.length, MentionSpan::class.java).size)
        assertEquals(1, merged.getSpans(0, merged.length, ImageSpan::class.java).size)
    }

    @Test
    fun dictatingOverAMentionDoesNotTurnTheDictationIntoAMention() {
        val merged = SpannableMerge.merge(spanned(), TextMerge.Range(mentionAt.first, mentionAt.second), "bob") as Spanned
        assertTrue(merged.getSpans(0, merged.length, MentionSpan::class.java).isEmpty())
        assertEquals("hi bob see", merged.toString().substring(0, 10))
    }

    @Test
    fun aSpanEnclosingTheSelectionKeepsCoveringTheNewText() {
        val base = SpannableString("one two three").apply { setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, 13, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        val merged = SpannableMerge.merge(base, TextMerge.Range(4, 7), "2") as Spanned
        val bold = merged.getSpans(0, merged.length, android.text.style.StyleSpan::class.java).single()
        assertEquals(0 to merged.length, merged.getSpanStart(bold) to merged.getSpanEnd(bold))
    }

    @Test
    fun plainStringContentWorksToo() {
        val merged = SpannableMerge.merge("abc", TextMerge.Range(1, 2), "XY")
        assertEquals("aXYc", merged.toString())
    }

    @Test
    fun agreesWithThePureStringMerge() {
        val range = TextMerge.normalizeSelection(body, 5, 9)
        assertEquals(TextMerge.merge(body, range, "zz").text, SpannableMerge.merge(spanned(), range, "zz").toString())
    }
}
