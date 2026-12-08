package com.opentalk.android.engine

import com.opentalk.android.api.MicForeground
import com.opentalk.android.model.MicEnsureResult

/**
 * Process-wide holder of the registered [MicForeground]: `BubbleService` (P6) sets [impl] in `onCreate` and clears it
 * in `onDestroy`. `ensure()` returns NEEDS_APP_OPEN while no service is registered.
 */
object MicForegroundHolder : MicForeground {
    @Volatile
    var impl: MicForeground? = null

    /**
     * Set while an OpenTalk window the user can see is up (the voice keyboard, the Android bubble's panel): a visible
     * window gives the process microphone access, so a dictation started from it needs no foreground-service promotion.
     * Wins over [impl].
     */
    @Volatile
    var visibleUi: MicForeground? = null

    override suspend fun ensure(): MicEnsureResult = (visibleUi ?: impl)?.ensure() ?: MicEnsureResult.NEEDS_APP_OPEN

    override fun invalidate() {
        impl?.invalidate()
    }

    override fun release() {
        impl?.release()
    }
}
