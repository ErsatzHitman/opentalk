package com.opentalk.android.access

import android.accessibilityservice.AccessibilityService
import com.opentalk.android.model.TargetApp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-local singleton to the connected accessibility service (PLAN 8.2): a weak reference to the service, the
 * `connected` flag and the last known [TargetApp]. The target is a hint only; the authoritative read happens at insert
 * time. The service feeds it through [onForegroundApp] / [onInputFocus]; nothing here ever sees node text.
 */
object AccessibilityBridge {
    /** Marker for "no window id recorded". */
    const val NO_WINDOW = -1

    /** Packages that never count as the dictation target: ourselves and the system UI (shade, nav bar, recents). */
    val IGNORED_PACKAGES: Set<String> = setOf("com.opentalk.android", "com.android.systemui")

    @Volatile
    private var serviceRef: WeakReference<AccessibilityService>? = null
    private val connectedFlow = MutableStateFlow(false)
    private val targetFlow = MutableStateFlow<TargetApp?>(null)
    private val generation = AtomicLong(0)
    private val editableWindow = AtomicInteger(NO_WINDOW)

    /** The foreground app and focused editable as last observed by the service. */
    val target: StateFlow<TargetApp?> = targetFlow.asStateFlow()

    val connected: StateFlow<Boolean> = connectedFlow.asStateFlow()

    /** The connected service, or null. */
    fun service(): AccessibilityService? = serviceRef?.get()

    /** Bumped on every (re)connect; the inserter clears its per-package method memory when it changes. */
    fun connectionGeneration(): Long = generation.get()

    /** Id of the window the last editable field was focused in, or [NO_WINDOW]. */
    fun lastEditableWindowId(): Int = editableWindow.get()

    fun attach(service: AccessibilityService) {
        serviceRef = WeakReference(service)
        generation.incrementAndGet()
        connectedFlow.value = true
    }

    fun detach(service: AccessibilityService) {
        if (serviceRef?.get() === service) {
            serviceRef = null
            connectedFlow.value = false
            targetFlow.value = null
            editableWindow.set(NO_WINDOW)
        }
    }

    fun isIgnoredPackage(packageName: String?): Boolean = packageName.isNullOrEmpty() || packageName in IGNORED_PACKAGES

    /** `typeWindowStateChanged` of an application window: [packageName] became the foreground app. */
    fun onForegroundApp(packageName: String, label: String?) {
        if (isIgnoredPackage(packageName)) return
        targetFlow.update { current ->
            if (current?.packageName == packageName) current else TargetApp(packageName, label, hasEditable = false, isSensitive = false)
        }
    }

    /**
     * `typeViewFocused`: the input focus moved to a node of [packageName] in [windowId]. [editable] says whether that
     * node is a text field; [sensitive] whether it is a password field (only meaningful for editables).
     */
    fun onInputFocus(packageName: String, label: String?, windowId: Int, editable: Boolean, sensitive: Boolean) {
        if (isIgnoredPackage(packageName)) return
        if (editable) editableWindow.set(windowId)
        targetFlow.value = TargetApp(packageName, label, hasEditable = editable, isSensitive = editable && sensitive)
    }

    /** Test seam: forget everything, as after a process restart. */
    internal fun resetForTest() {
        serviceRef = null
        connectedFlow.value = false
        targetFlow.value = null
        editableWindow.set(NO_WINDOW)
    }
}
