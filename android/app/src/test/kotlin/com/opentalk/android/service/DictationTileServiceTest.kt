package com.opentalk.android.service

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.service.quicksettings.Tile
import androidx.test.core.app.ApplicationProvider
import com.opentalk.android.model.DictationUiState
import com.opentalk.android.model.UiPhase
import com.opentalk.android.util.Intents
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class DictationTileServiceTest {
    private lateinit var app: Application
    private lateinit var deps: TestBubbleDeps
    private val originalFactory = BubbleServiceDeps.factory

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        deps = TestBubbleDeps(app).also { it.install() }
    }

    @After
    fun tearDown() {
        BubbleServiceDeps.factory = originalFactory
    }

    private fun idle() = shadowOf(android.os.Looper.getMainLooper()).idle()

    /** The service as the system binds it: Robolectric creates the tile on first access. */
    private fun listening(): DictationTileService {
        val s = Robolectric.buildService(DictationTileService::class.java).create().get()
        s.onStartListening()
        idle()
        return s
    }

    @Test
    fun anIdleTileIsInactiveWithTheMicrophoneGranted() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val s = listening()
        assertEquals(Tile.STATE_INACTIVE, s.qsTile.state)
    }

    @Test
    fun itMirrorsEveryPhaseAsActiveAndBackAgain() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val s = listening()
        for (p in listOf(UiPhase.PREPARING, UiPhase.RECORDING, UiPhase.THINKING)) {
            deps.fakeController.uiState.value = DictationUiState(phase = p)
            idle()
            assertEquals("phase $p", Tile.STATE_ACTIVE, s.qsTile.state)
        }
        deps.fakeController.uiState.value = DictationUiState(phase = UiPhase.IDLE)
        idle()
        assertEquals(Tile.STATE_INACTIVE, s.qsTile.state)
    }

    @Test
    fun withoutTheMicrophonePermissionTheTileIsUnavailable() {
        val s = listening()
        assertEquals(Tile.STATE_UNAVAILABLE, s.qsTile.state)
        assertEquals(app.getString(com.opentalk.android.R.string.tile_subtitle_no_mic), s.qsTile.subtitle)
    }

    @Test
    fun stoppingListeningStopsTheMirror() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val s = listening()
        s.onStopListening()
        deps.fakeController.uiState.value = DictationUiState(phase = UiPhase.RECORDING)
        idle()
        assertEquals(Tile.STATE_INACTIVE, s.qsTile.state)
    }

    @Test
    fun aClickPromotesTheMicrophoneThenToggles() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val s = listening()
        s.onClick()
        val started = generateSequence { shadowOf(app).nextStartedService }.toList()
        assertEquals(2, started.size)
        assertEquals(Intents.ACTION_PROMOTE_MIC, started[0].action)
        assertEquals(Intents.ACTION_TOGGLE, started[1].action)
        for (i in started) assertEquals(ComponentName(app, BubbleService::class.java), i.component)
    }
}
