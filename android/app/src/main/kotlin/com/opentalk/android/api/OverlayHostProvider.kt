package com.opentalk.android.api

import kotlinx.coroutines.flow.StateFlow

/** Implemented by P7 (AccessibilityOverlayHost), consumed by P6 BubbleWindow. */
interface OverlayHostProvider {
    /** Accessibility service connected. */
    val connected: StateFlow<Boolean>

    /** The connected AccessibilityService (usable to add TYPE_ACCESSIBILITY_OVERLAY windows), else null. */
    fun accessibilityContext(): android.content.Context?
}
