package com.opentalk.android.access

import com.opentalk.android.api.TargetTracker
import com.opentalk.android.model.TargetApp
import kotlinx.coroutines.flow.StateFlow

/**
 * Foreground app + focused editable tracking (PLAN 8.2). The own package, system UI and IME windows are filtered
 * by the service before they reach [AccessibilityBridge]; the value is a hint, never an authority.
 */
class AccessibilityTargetTracker : TargetTracker {
    override val target: StateFlow<TargetApp?> get() = AccessibilityBridge.target

    override fun snapshot(): TargetApp? = AccessibilityBridge.target.value
}
