package com.opentalk.android.ui.home

import androidx.annotation.StringRes
import com.opentalk.android.R
import com.opentalk.android.model.UiPhase
import com.opentalk.android.ui.onboarding.PermissionState

/** The status chip at the top of Home. */
enum class HomeStatus(@StringRes val label: Int) {
    READY(R.string.ui_home_status_ready),
    STARTING(R.string.ui_home_status_starting),
    RECORDING(R.string.ui_home_status_recording),
    TRANSCRIBING(R.string.ui_home_status_transcribing),
}

/** What switching the bubble on needs. */
enum class BubbleToggle {
    /** The bubble was switched on and the service started. */
    ENABLED,

    /** The bubble was switched off and the service asked to quit. */
    DISABLED,

    /** The Android bubble (no special access) was switched on and Android shows it. */
    SYSTEM_ENABLED,

    /** The Android bubble was switched on but notifications or the app's Bubbles setting block it: open that setting. */
    NEEDS_BUBBLE_SETTINGS,

    /** Required permissions are missing: nothing changed; send the user to the wizard. */
    NEEDS_SETUP,
}

object HomeLogic {
    fun status(phase: UiPhase): HomeStatus = when (phase) {
        UiPhase.IDLE -> HomeStatus.READY
        UiPhase.PREPARING -> HomeStatus.STARTING
        UiPhase.RECORDING -> HomeStatus.RECORDING
        UiPhase.THINKING -> HomeStatus.TRANSCRIBING
    }

    /**
     * Switching the bubble ON uses the classic bubble when it can run (microphone AND (accessibility OR overlay)), else
     * Android's own bubble, which needs no restricted setting (Android 11+). Switching it off always works.
     * [systemAllowed] is evaluated only for the Android bubble, after it was turned on.
     */
    fun toggle(wantOn: Boolean, perms: PermissionState, systemAllowed: () -> Boolean = { perms.systemBubbleAllowed }): BubbleToggle = when {
        !wantOn -> BubbleToggle.DISABLED
        perms.canEnableBubble -> BubbleToggle.ENABLED
        !perms.mic || !perms.systemBubbleSupported -> BubbleToggle.NEEDS_SETUP
        systemAllowed() -> BubbleToggle.SYSTEM_ENABLED
        else -> BubbleToggle.NEEDS_BUBBLE_SETTINGS
    }

    /** The bubble is switched on in the config but a required permission has since been revoked. */
    fun permissionsLost(bubbleEnabled: Boolean, perms: PermissionState): Boolean = bubbleEnabled && !perms.canEnableBubble
}
