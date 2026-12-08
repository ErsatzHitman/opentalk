package com.opentalk.android.service

import android.service.quicksettings.Tile
import com.opentalk.android.R
import com.opentalk.android.model.UiPhase
import org.junit.Assert.assertEquals
import org.junit.Test

class TileMirrorTest {
    @Test
    fun idleIsInactive() {
        assertEquals(Tile.STATE_INACTIVE, TileMirror.stateFor(UiPhase.IDLE, micGranted = true))
    }

    @Test
    fun everyBusyPhaseIsActive() {
        for (p in listOf(UiPhase.PREPARING, UiPhase.RECORDING, UiPhase.THINKING)) {
            assertEquals(Tile.STATE_ACTIVE, TileMirror.stateFor(p, true))
        }
    }

    @Test
    fun withoutTheMicrophonePermissionTheTileIsUnavailableInEveryPhase() {
        for (p in UiPhase.values()) assertEquals(Tile.STATE_UNAVAILABLE, TileMirror.stateFor(p, false))
    }

    @Test
    fun subtitlesFollowThePhase() {
        assertEquals(R.string.tile_subtitle_idle, TileMirror.subtitleFor(UiPhase.IDLE, true))
        assertEquals(R.string.tile_subtitle_recording, TileMirror.subtitleFor(UiPhase.RECORDING, true))
        assertEquals(R.string.tile_subtitle_recording, TileMirror.subtitleFor(UiPhase.PREPARING, true))
        assertEquals(R.string.tile_subtitle_thinking, TileMirror.subtitleFor(UiPhase.THINKING, true))
        assertEquals(R.string.tile_subtitle_no_mic, TileMirror.subtitleFor(UiPhase.IDLE, false))
    }
}
