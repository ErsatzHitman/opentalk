package com.opentalk.android.service

import com.opentalk.android.api.MicForeground
import com.opentalk.android.model.MicEnsureResult

/** The promotion ladder of PLAN 12.3 (Package 6). The P0 stub reports that the app has to be opened. */
class MicForegroundController : MicForeground {
    override suspend fun ensure(): MicEnsureResult = MicEnsureResult.NEEDS_APP_OPEN
    override fun invalidate() {}
    override fun release() {}
}
