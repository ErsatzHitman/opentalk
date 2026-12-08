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
     * Switching the bubble ON needs the microphone AND (accessibility OR overlay) (PLAN 12.2); switching it off
     * always works.
     */
    fun toggle(wantOn: Boolean, perms: PermissionState): BubbleToggle = when {
        !wantOn -> BubbleToggle.DISABLED
        perms.canEnableBubble -> BubbleToggle.ENABLED
        else -> BubbleToggle.NEEDS_SETUP
    }

    /** The bubble is switched on in the config but a required permission has since been revoked. */
    fun permissionsLost(bubbleEnabled: Boolean, perms: PermissionState): Boolean = bubbleEnabled && !perms.canEnableBubble
}
