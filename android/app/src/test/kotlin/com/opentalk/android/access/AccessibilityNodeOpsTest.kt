package com.opentalk.android.access

import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** The real node adapter: which framework actions and argument keys it sends. */
@RunWith(RobolectricTestRunner::class)
class AccessibilityNodeOpsTest {
    private fun node(): AccessibilityNodeInfo = AccessibilityNodeInfo.obtain().apply {
        isEditable = true
        text = "hello"
        setTextSelection(1, 3)
    }

    @Test
    fun readsTheNodeState() {
        val n = node()
        val ops = AccessibilityNodeOps(n)
        assertEquals("hello", ops.text().toString())
        assertEquals(NodeOps.Selection(1, 3), ops.selection())
        assertTrue(ops.isEditable())
        assertFalse(ops.isPassword())
        assertFalse(ops.isShowingHint())
    }

    @Test
    fun passwordFlagAndInputTypeBothCount() {
        val n = node().apply { isPassword = true }
        assertTrue(AccessibilityNodeOps(n).isPassword())
        val m = node().apply { inputType = 0x00000081 }
        assertTrue(AccessibilityNodeOps(m).isPassword())
    }

    @Test
    fun setTextSendsTheMergedCharSequenceAsTheArgument() {
        val n = node()
        val merged: CharSequence = android.text.SpannableStringBuilder("he-llo")
        assertTrue(AccessibilityNodeOps(n).setText(merged))
        val performed = shadowOf(n).performedActionsWithArgs.single()
        val action = performed.first
        val args = performed.second
        assertEquals(AccessibilityNodeInfo.ACTION_SET_TEXT, action)
        assertEquals("he-llo", args.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE).toString())
    }

    @Test
    fun setSelectionCollapsesToTheCaret() {
        val n = node()
        AccessibilityNodeOps(n).setSelection(4)
        val performed = shadowOf(n).performedActionsWithArgs.single()
        val action = performed.first
        val args = performed.second
        assertEquals(AccessibilityNodeInfo.ACTION_SET_SELECTION, action)
        assertEquals(4, args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT))
        assertEquals(4, args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT))
    }

    @Test
    fun pasteUsesActionPaste() {
        val n = node()
        AccessibilityNodeOps(n).paste()
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_PASTE), shadowOf(n).performedActions)
    }
}
