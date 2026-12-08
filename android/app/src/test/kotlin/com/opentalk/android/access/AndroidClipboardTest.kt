package com.opentalk.android.access

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AndroidClipboardTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager get() = context.getSystemService(ClipboardManager::class.java)

    @Test
    fun sensitiveWritesSetExtraIsSensitive() {
        assertTrue(AndroidClipboard(context).setText("dictated words", sensitive = true))
        val clip = manager.primaryClip!!
        assertEquals("dictated words", clip.getItemAt(0).text.toString())
        assertTrue(clip.description.extras!!.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        assertEquals("android.content.extra.IS_SENSITIVE", ClipDescription.EXTRA_IS_SENSITIVE)
        assertEquals(ClipDescription.EXTRA_IS_SENSITIVE, AndroidClipboard.EXTRA_IS_SENSITIVE)
    }

    @Test
    fun nonSensitiveWritesCarryNoFlag() {
        assertTrue(AndroidClipboard(context).setText("plain", sensitive = false))
        val extras = manager.primaryClip!!.description.extras
        assertTrue(extras == null || !extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
    }

    @Test
    fun theLabelNeverContainsTheText() {
        AndroidClipboard(context).setText("my secret sentence", sensitive = true)
        val label = manager.primaryClip!!.description.label.toString()
        assertFalse(label.contains("secret"))
    }

    @Test
    fun aLaterWriteReplacesTheClip() {
        val clipboard = AndroidClipboard(context)
        clipboard.setText("one", sensitive = true)
        clipboard.setText("two", sensitive = false)
        assertEquals("two", manager.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test
    fun aMissingClipboardServiceReturnsFalseInsteadOfThrowing() {
        val noService = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = null
        }
        assertFalse(AndroidClipboard(noService).setText("x", sensitive = true))
    }

    private fun advance(ms: Long) = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms))

    @Test
    fun clearOwnRemovesTheClipAfterTheDelay() {
        val clipboard = AndroidClipboard(context)
        clipboard.setText("dictated words", sensitive = true)
        clipboard.clearOwn()
        advance(AndroidClipboard.CLEAR_DELAY_MS - 100)
        assertTrue("still there while the target app reads it", manager.hasPrimaryClip())
        advance(200)
        assertFalse(manager.hasPrimaryClip())
    }

    @Test
    fun clearOwnLeavesAClipTheUserCopiedInTheMeantime() {
        val clipboard = AndroidClipboard(context)
        clipboard.setText("dictated words", sensitive = true)
        clipboard.clearOwn()
        advance(500)
        manager.setPrimaryClip(ClipData.newPlainText("user", "something else"))
        advance(AndroidClipboard.CLEAR_DELAY_MS)
        assertEquals("something else", manager.primaryClip!!.getItemAt(0).text.toString())
    }
}
