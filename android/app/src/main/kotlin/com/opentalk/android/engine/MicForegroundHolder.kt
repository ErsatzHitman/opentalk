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

    override suspend fun ensure(): MicEnsureResult = impl?.ensure() ?: MicEnsureResult.NEEDS_APP_OPEN

    override fun invalidate() {
        impl?.invalidate()
    }

    override fun release() {
        impl?.release()
    }
}
