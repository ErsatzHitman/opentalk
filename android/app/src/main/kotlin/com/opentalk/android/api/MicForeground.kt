package com.opentalk.android.api

import com.opentalk.android.model.MicEnsureResult

/** Implemented by the service layer, called by the controller. */
interface MicForeground {
    /**
     * READY = the process may record (FGS promoted to the microphone type); NEEDS_APP_OPEN = every promotion path
     * was refused; NO_PERMISSION = RECORD_AUDIO not granted.
     */
    suspend fun ensure(): MicEnsureResult

    /** The controller saw a silenced recorder: forget the cached promotion so the next ensure() re-promotes. */
    fun invalidate()

    /** Reserved; no-op in v1. */
    fun release()
}
