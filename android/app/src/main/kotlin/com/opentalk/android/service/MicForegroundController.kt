package com.opentalk.android.service

import com.opentalk.android.api.MicForeground
import com.opentalk.android.model.MicEnsureResult
import com.opentalk.android.util.OtLog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What the promotion ladder needs from the service. Every call is made on the main thread. */
interface MicPromoter {
    /** `RECORD_AUDIO` is granted. */
    fun hasMicPermission(): Boolean

    /** Whether the foreground service currently carries the microphone type. */
    val promoted: StateFlow<Boolean>

    /** `startForeground(..., SPECIAL_USE | MICROPHONE)`; true when it did not throw. */
    fun promoteMic(): Boolean

    /** Drops the microphone type so the next [promoteMic] is judged afresh by the system. */
    fun demote()

    /** Starts [MicBootstrapActivity]; false when the system refused. */
    fun startBootstrap(): Boolean

    /** R3: tells the user (notification, once per boot) that the app has to be opened. */
    fun notifyNeedsApp()
}

/**
 * The microphone promotion ladder of PLAN 12.3, behind [MicForeground]:
 * R0 already promoted -> READY; R1 promote straight from the overlay tap; R2 [MicBootstrapActivity] (non-focusable 1x1
 * window, so the target field keeps its IME) and wait up to [bootstrapTimeoutMs] for the promotion; R3 NEEDS_APP_OPEN.
 * [useBootstrapActivity] is the switch of spike S1e (`BubbleService.USE_BOOTSTRAP_ACTIVITY`).
 */
class MicForegroundController(
    private val promoter: MicPromoter,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val useBootstrapActivity: Boolean = BubbleService.USE_BOOTSTRAP_ACTIVITY,
    private val bootstrapTimeoutMs: Long = BOOTSTRAP_TIMEOUT_MS,
) : MicForeground {
    private val scope = CoroutineScope(SupervisorJob() + main)

    override suspend fun ensure(): MicEnsureResult {
        if (!promoter.hasMicPermission()) return MicEnsureResult.NO_PERMISSION
        return withContext(main) {
            if (promoter.promoted.value) return@withContext MicEnsureResult.READY
            // R1: the tap itself may count as an eligible context
            if (promoter.promoteMic()) return@withContext MicEnsureResult.READY
            // R2: a visible, non-focusable activity window
            if (useBootstrapActivity && promoter.startBootstrap()) {
                val ok = withTimeoutOrNull(bootstrapTimeoutMs) { promoter.promoted.first { it } }
                if (ok == true) return@withContext MicEnsureResult.READY
            }
            // R3: the app has to be opened (or the notification action tapped)
            OtLog.i(TAG, "microphone promotion refused on every path")
            promoter.notifyNeedsApp()
            MicEnsureResult.NEEDS_APP_OPEN
        }
    }

    /** The controller saw a silenced recorder: forget the cached promotion. Runs on the main thread. */
    override fun invalidate() {
        scope.launch { promoter.demote() }
    }

    override fun release() {}

    companion object {
        const val BOOTSTRAP_TIMEOUT_MS = 1500L
        private const val TAG = "MicForeground"
    }
}
