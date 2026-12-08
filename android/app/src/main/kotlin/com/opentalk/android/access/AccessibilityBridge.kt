package com.opentalk.android.access

import android.accessibilityservice.AccessibilityService
import com.opentalk.android.model.TargetApp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.lang.ref.WeakReference

/** Process-local singleton to the connected accessibility service (Package 7 extends it). */
object AccessibilityBridge {
    private var serviceRef: WeakReference<AccessibilityService>? = null
    private val connectedFlow = MutableStateFlow(false)

    /** The foreground app and focused editable as last observed by the service. */
    val target = MutableStateFlow<TargetApp?>(null)

    val connected: StateFlow<Boolean> = connectedFlow

    /** The connected service, or null. */
    fun service(): AccessibilityService? = serviceRef?.get()

    fun attach(service: AccessibilityService) {
        serviceRef = WeakReference(service)
        connectedFlow.value = true
    }

    fun detach(service: AccessibilityService) {
        if (serviceRef?.get() === service) {
            serviceRef = null
            connectedFlow.value = false
            target.value = null
        }
    }
}
