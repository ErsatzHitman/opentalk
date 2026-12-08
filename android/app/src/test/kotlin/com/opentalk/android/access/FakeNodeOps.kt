package com.opentalk.android.access

import com.opentalk.android.testing.FakeClipboardWriter

/**
 * Scriptable node. The app owns the truth ([appText]); the node snapshot returned by [text] only moves on [refresh], like
 * a real `AccessibilityNodeInfo`. `SET_TEXT` is applied [applyDelayMs] of virtual time after the call (0 = immediately),
 * optionally through [transform] (auto-capitalise, max length, markdown...). PASTE inserts the fake clipboard's last write.
 */
class FakeNodeOps(
    initial: CharSequence = "",
    var selStart: Int = -1,
    var selEnd: Int = -1,
    var hint: Boolean = false,
    var password: Boolean = false,
    var editable: Boolean = true,
    var setTextResult: Boolean = true,
    var applyDelayMs: Long = 0,
    var pasteResult: Boolean = true,
    var pasteApplies: Boolean = true,
    var transform: (CharSequence) -> CharSequence = { it },
    private val clipboard: FakeClipboardWriter? = null,
    private val now: () -> Long = { 0L },
) : NodeOps {
    var appText: CharSequence = initial
    private var visible: CharSequence = initial
    private var pending: Pair<CharSequence, Long>? = null

    val calls = mutableListOf<String>()
    val setTextArgs = mutableListOf<CharSequence>()
    val selections = mutableListOf<Int>()
    var released = 0

    private fun settle() {
        val p = pending ?: return
        if (now() >= p.second) {
            appText = transform(p.first)
            pending = null
        }
    }

    override fun text(): CharSequence? = visible
    override fun selection(): NodeOps.Selection = NodeOps.Selection(selStart, selEnd)
    override fun isShowingHint(): Boolean = hint
    override fun isPassword(): Boolean = password
    override fun isEditable(): Boolean = editable

    override fun refresh(): Boolean {
        calls += "refresh"
        settle()
        visible = appText
        return true
    }

    override fun setText(text: CharSequence): Boolean {
        calls += "setText"
        setTextArgs += text
        if (!setTextResult) return false
        pending = text to now() + applyDelayMs
        settle()
        return true
    }

    override fun setSelection(position: Int): Boolean {
        calls += "setSelection"
        selections += position
        return true
    }

    override fun paste(): Boolean {
        calls += "paste"
        if (!pasteResult) return false
        if (pasteApplies) {
            val clip = clipboard?.writes?.lastOrNull()?.first.orEmpty()
            val t = appText.toString()
            val s = if (selStart < 0) t.length else selStart
            appText = t.substring(0, s) + clip + t.substring(if (selEnd < 0) t.length else selEnd)
        }
        return true
    }

    override fun release() {
        released++
    }

    fun count(call: String) = calls.count { it == call }
}

class FakeNodeSource(
    var connected: Boolean = true,
    var focused: FocusedInput? = null,
) : NodeSource {
    override fun isConnected(): Boolean = connected
    override fun focusedInput(): FocusedInput? = focused
}
