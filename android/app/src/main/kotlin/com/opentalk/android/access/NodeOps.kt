package com.opentalk.android.access

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.opentalk.android.util.OtLog
import com.opentalk.android.util.Sdk

/**
 * Everything the insert algorithm needs from the focused text node (PLAN 8.3). The algorithm only talks to this
 * interface so it can be tested with fakes, including ones that apply SET_TEXT after a delay. Implementations are
 * used from one coroutine at a time; none of the members may log the node's text.
 */
interface NodeOps {
    /** Current text, `null` when the node has none. While a hint is shown this IS the hint (see [isShowingHint]). */
    fun text(): CharSequence?
    fun selection(): Selection
    fun isShowingHint(): Boolean
    fun isPassword(): Boolean
    fun isEditable(): Boolean

    /** Re-reads the node from the app; `false` when the node is no longer valid. */
    fun refresh(): Boolean

    /** `ACTION_SET_TEXT`. `false` means the app did nothing. */
    fun setText(text: CharSequence): Boolean
    fun setSelection(position: Int): Boolean

    /** `ACTION_PASTE`. */
    fun paste(): Boolean

    /** Hands the underlying framework object back (`recycle()` below API 33). Safe to call once. */
    fun release() {}

    data class Selection(val start: Int, val end: Int)
}

/** The focused text node of the active window plus the package that owns it. */
class FocusedInput(val ops: NodeOps, val packageName: String?)

/** Where the inserter gets its node from; [BridgeNodeSource] is the real one. */
interface NodeSource {
    /** The accessibility service is connected. */
    fun isConnected(): Boolean

    /** Input-focused node of the app underneath the overlay, `null` when there is none. */
    fun focusedInput(): FocusedInput?
}

/** [NodeOps] over a real [AccessibilityNodeInfo]. */
class AccessibilityNodeOps(private val node: AccessibilityNodeInfo) : NodeOps {
    override fun text(): CharSequence? = node.text
    override fun selection(): NodeOps.Selection = NodeOps.Selection(node.textSelectionStart, node.textSelectionEnd)
    override fun isShowingHint(): Boolean = node.isShowingHintText
    override fun isPassword(): Boolean = NodeSafety.isSensitive(node.isPassword, node.inputType)
    override fun isEditable(): Boolean = node.isEditable
    override fun refresh(): Boolean = node.refresh()

    override fun setText(text: CharSequence): Boolean {
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    override fun setSelection(position: Int): Boolean {
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, position)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, position)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
    }

    override fun paste(): Boolean = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)

    override fun release() = recycleCompat(node)

    companion object {
        /** `recycle()` is a no-op from API 33 on and deprecated there; below it the pool still expects it. */
        @Suppress("DEPRECATION")
        internal fun recycleCompat(node: AccessibilityNodeInfo?) {
            if (node != null && Sdk.int < 33) {
                try {
                    node.recycle()
                } catch (_: IllegalStateException) {
                    // already recycled
                }
            }
        }
    }
}

/** [NodeSource] over [AccessibilityBridge]: finds the input-focused node of the app under the overlay. */
object BridgeNodeSource : NodeSource {
    override fun isConnected(): Boolean = AccessibilityBridge.service() != null

    override fun focusedInput(): FocusedInput? = try {
        findFocusedInput()
    } catch (e: RuntimeException) {
        // The service or the window can die between two binder calls; "no node" is the safe answer.
        OtLog.w("OtAccess", "focused node lookup failed", e)
        null
    }

    private fun findFocusedInput(): FocusedInput? {
        val service = AccessibilityBridge.service() ?: return null
        var node: AccessibilityNodeInfo? = null
        val root = try {
            service.rootInActiveWindow
        } catch (_: RuntimeException) {
            null
        }
        try {
            node = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } finally {
            if (node !== root) AccessibilityNodeOps.recycleCompat(root)
        }
        if (node == null) node = focusedInWindowOfLastEditable(service)
        val found = node ?: return null
        return FocusedInput(AccessibilityNodeOps(found), found.packageName?.toString())
    }

    /** The overlay or a transient window can hide the editor from `rootInActiveWindow`: look in the window it last lived in. */
    private fun focusedInWindowOfLastEditable(service: AccessibilityService): AccessibilityNodeInfo? {
        val windowId = AccessibilityBridge.lastEditableWindowId()
        if (windowId == AccessibilityBridge.NO_WINDOW) return null
        val windows = try {
            service.windows
        } catch (_: RuntimeException) {
            return null
        }
        var found: AccessibilityNodeInfo? = null
        for (window in windows) {
            if (found == null && window.id == windowId) {
                val windowRoot = window.root
                found = windowRoot?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (found !== windowRoot) AccessibilityNodeOps.recycleCompat(windowRoot)
            }
            @Suppress("DEPRECATION")
            if (Sdk.int < 33) window.recycle()
        }
        return found
    }
}
