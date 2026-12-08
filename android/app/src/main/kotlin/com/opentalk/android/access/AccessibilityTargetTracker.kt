package com.opentalk.android.access

import com.opentalk.android.api.TargetTracker
import com.opentalk.android.model.TargetApp
import kotlinx.coroutines.flow.StateFlow

/** Foreground app + focused editable tracking (Package 7); reads [AccessibilityBridge]. */
class AccessibilityTargetTracker : TargetTracker {
    override val target: StateFlow<TargetApp?> get() = AccessibilityBridge.target

    override fun snapshot(): TargetApp? = AccessibilityBridge.target.value
}
