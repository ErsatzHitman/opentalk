package com.opentalk.android.service

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import com.opentalk.android.R
import com.opentalk.android.model.UiPhase
import com.opentalk.android.util.Intents
import com.opentalk.android.util.OtLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** The mapping from the dictation phase to the tile (PLAN 7.5), pure so it is JVM-tested. */
object TileMirror {
    /** `Tile.STATE_*`: unavailable without the microphone permission, active while recording or transcribing. */
    fun stateFor(phase: UiPhase, micGranted: Boolean): Int = when {
        !micGranted -> Tile.STATE_UNAVAILABLE
        phase == UiPhase.IDLE -> Tile.STATE_INACTIVE
        else -> Tile.STATE_ACTIVE
    }

    @StringRes
    fun subtitleFor(phase: UiPhase, micGranted: Boolean): Int = when {
        !micGranted -> R.string.tile_subtitle_no_mic
        phase == UiPhase.IDLE -> R.string.tile_subtitle_idle
        phase == UiPhase.THINKING -> R.string.tile_subtitle_thinking
        else -> R.string.tile_subtitle_recording
    }
}

/**
 * Quick Settings tile mirroring the dictation phase (PLAN 7.5). Declared `ACTIVE_TILE` + `TOGGLEABLE_TILE`, so
 * [BubbleService] can ask the system to bind it ([requestRefresh]) whenever the phase changes. A click is a user
 * interaction: it promotes the microphone type first and then toggles dictation.
 */
class DictationTileService : TileService() {
    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        apply(currentPhase())
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = s
        s.launch {
            BubbleServiceDeps.get(this@DictationTileService).controller.state.collect { apply(it.phase) }
        }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        try {
            Intents.promoteMic(this) // path 2c: the click is an eligible context for the microphone type
            ContextCompat.startForegroundService(this, Intent(this, BubbleService::class.java).setAction(Intents.ACTION_TOGGLE))
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "tile click could not start the service", e)
        }
    }

    private fun currentPhase(): UiPhase = BubbleServiceDeps.get(this).controller.state.value.phase

    private fun apply(phase: UiPhase) {
        val tile = qsTile ?: return
        val mic = micGranted(this)
        tile.state = TileMirror.stateFor(phase, mic)
        tile.subtitle = getString(TileMirror.subtitleFor(phase, mic))
        tile.updateTile()
    }

    companion object {
        private const val TAG = "DictationTile"

        fun micGranted(ctx: Context): Boolean =
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        /** Asks the system to bind the tile so it can update (needed because the process changes the phase, not the user). */
        fun requestRefresh(ctx: Context) {
            try {
                requestListeningState(ctx, ComponentName(ctx, DictationTileService::class.java))
            } catch (e: RuntimeException) {
                OtLog.w(TAG, "tile refresh refused", e)
            }
        }
    }
}
