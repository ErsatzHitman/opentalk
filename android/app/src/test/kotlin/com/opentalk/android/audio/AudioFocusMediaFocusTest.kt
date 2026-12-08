package com.opentalk.android.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class AudioFocusMediaFocusTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val shadow get() = shadowOf(ctx.getSystemService(AudioManager::class.java))

    @Test
    fun `acquire requests transient focus for speech and release abandons it`() {
        val focus = AudioFocusMediaFocus(ctx)
        assertTrue(focus.acquire())
        val req = shadow.lastAudioFocusRequest?.audioFocusRequest
        assertNotNull(req)
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, req!!.focusGain)
        assertEquals(AudioAttributes.USAGE_MEDIA, req.audioAttributes.usage)
        assertEquals(AudioAttributes.CONTENT_TYPE_SPEECH, req.audioAttributes.contentType)
        assertFalse("never accepts delayed gain", req.acceptsDelayedFocusGain())
        assertNull("nothing abandoned yet", shadow.lastAbandonedAudioFocusRequest)
        focus.release()
        assertNotNull("abandoned", shadow.lastAbandonedAudioFocusRequest)
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, shadow.lastAbandonedAudioFocusRequest.focusGain)
    }

    @Test
    fun `a refused request reports false and release is then a no op`() {
        shadow.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val focus = AudioFocusMediaFocus(ctx)
        assertFalse(focus.acquire())
        focus.release() // nothing to abandon, must not throw
    }

    @Test
    fun `acquire is idempotent and release is idempotent`() {
        val focus = AudioFocusMediaFocus(ctx)
        assertTrue(focus.acquire())
        val first = shadow.lastAudioFocusRequest
        assertTrue(focus.acquire())
        assertTrue("no second request", shadow.lastAudioFocusRequest === first)
        focus.release()
        focus.release()
    }
}
