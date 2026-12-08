package com.opentalk.android.audio

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AndroidCuePlayerTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `start duration comes from the synthesis`() {
        assertEquals(CueSynth.startDurationMs, AndroidCuePlayer(ctx).startDurationMs)
        assertEquals(220L, AndroidCuePlayer(ctx).startDurationMs)
    }

    @Test
    fun `release before any cue and cues after release are harmless`() {
        val p = AndroidCuePlayer(ctx)
        p.release()
        p.playStart()
        p.playStop()
        p.release()
    }

    @Test
    fun `a disabled player never starts a thread`() {
        val p = AndroidCuePlayer(ctx, enabled = { false })
        p.playStart()
        p.playStop()
        p.release()
    }
}
