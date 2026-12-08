package com.opentalk.android.access

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.opentalk.android.util.OtLog

/**
 * Finds the focused text field and tells [AccessibilityBridge] about the foreground app (PLAN 8.1 / 8.2). Insertion
 * itself runs from [AccessibilityTextInserter] through [BridgeNodeSource]; this class only observes three event types
 * (window state, view focus, window changes) and never reads, stores or logs node text.
 */
class OpenTalkAccessibilityService : AccessibilityService() {
    /** Window id of the application window last reported as foreground (avoids re-reading its root on every window event). */
    private var activeWindowId = AccessibilityBridge.NO_WINDOW

    /** Public (the framework callback is protected) so tests can drive the lifecycle. */
    public override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityBridge.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        try {
            when (event.eventType) {
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> onWindowState(event)
                AccessibilityEvent.TYPE_VIEW_FOCUSED -> onViewFocused(event)
                AccessibilityEvent.TYPE_WINDOWS_CHANGED -> onWindowsChanged(event)
                else -> Unit // the config subscribes to the three types above only
            }
        } catch (e: RuntimeException) {
            // The node or window can die between the event and our read; the target is only a hint.
            OtLog.w(TAG, "event handling failed", e)
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        AccessibilityBridge.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        AccessibilityBridge.detach(this)
        super.onDestroy()
    }

    private fun onWindowState(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString()
        if (AccessibilityBridge.isIgnoredPackage(pkg) || isIgnoredWindowType(event.windowId)) return
        activeWindowId = event.windowId
        AccessibilityBridge.onForegroundApp(pkg!!, AppLabels.label(packageManager, pkg))
    }

    private fun onViewFocused(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString()
        if (AccessibilityBridge.isIgnoredPackage(pkg) || isIgnoredWindowType(event.windowId)) return
        val source: AccessibilityNodeInfo? = event.source
        try {
            val editable = source?.isEditable == true
            val sensitive = source != null && NodeSafety.isSensitive(source.isPassword, source.inputType)
            AccessibilityBridge.onInputFocus(pkg!!, AppLabels.label(packageManager, pkg), event.windowId, editable, sensitive)
        } finally {
            AccessibilityNodeOps.recycleCompat(source)
        }
    }

    /** Catches a foreground change whose window-state event was missed or filtered (split screen, closed dialogs). */
    private fun onWindowsChanged(event: AccessibilityEvent) {
        if (event.windowChanges and AccessibilityEvent.WINDOWS_CHANGE_ACTIVE == 0) return
        val active = windows.firstOrNull { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION } ?: return
        if (active.id == activeWindowId) return
        val root = active.root ?: return
        try {
            val pkg = root.packageName?.toString()
            if (AccessibilityBridge.isIgnoredPackage(pkg)) return
            activeWindowId = active.id
            AccessibilityBridge.onForegroundApp(pkg!!, AppLabels.label(packageManager, pkg))
        } finally {
            AccessibilityNodeOps.recycleCompat(root)
        }
    }

    /** IME, our own accessibility overlay and the split-screen divider never count as the dictation target. */
    private fun isIgnoredWindowType(windowId: Int): Boolean {
        if (windowId < 0) return false
        // `windows` is an IPC that builds the whole window list: look a window up once, not on every focus event in it
        if (windowId == checkedWindowId) return checkedIgnored
        val type = windows.firstOrNull { it.id == windowId }?.type ?: return false // unknown (yet): do not cache
        val ignored = type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
            type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
            type == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
        checkedWindowId = windowId
        checkedIgnored = ignored
        return ignored
    }

    private var checkedWindowId = -1
    private var checkedIgnored = false

    private companion object {
        const val TAG = "OtAccess"
    }
}
