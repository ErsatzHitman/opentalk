package com.opentalk.android.access

import android.content.Context
import com.opentalk.android.api.OverlayHostProvider
import kotlinx.coroutines.flow.StateFlow

/** [OverlayHostProvider] over [AccessibilityBridge]: a context only while the service is connected. */
object AccessibilityOverlayHost : OverlayHostProvider {
    override val connected: StateFlow<Boolean> get() = AccessibilityBridge.connected

    override fun accessibilityContext(): Context? = AccessibilityBridge.service()
}
