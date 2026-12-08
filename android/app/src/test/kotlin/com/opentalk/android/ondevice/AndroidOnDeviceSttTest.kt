package com.opentalk.android.ondevice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.opentalk.android.api.OnDeviceMode
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSpeechRecognizer

/**
 * Mode decisions and the unavailable paths. The Robolectric test thread IS the main looper thread, so nothing here may
 * reach `withContext(Dispatchers.Main)`; the SpeechRecognizer wiring itself is a device item (PLAN 17.3 item 4).
 */
@RunWith(RobolectricTestRunner::class)
class AndroidOnDeviceSttTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val stt = AndroidOnDeviceStt(ctx)

    @Before
    fun noRecognitionService() {
        ShadowSpeechRecognizer.setIsOnDeviceRecognitionAvailable(false)
    }

    private fun expectError(code: SttErrorCode, block: suspend () -> Unit) {
        try {
            runBlocking { block() }
            fail("expected $code")
        } catch (e: SttException) {
            assertEquals(code, e.code)
        }
    }

    @Test
    fun `without an on-device recognizer the mode is never FED and transcribe fails with NOT_CONFIGURED`() {
        assertNotEquals(OnDeviceMode.FED, stt.mode)
        expectError(SttErrorCode.NOT_CONFIGURED) { stt.transcribe(PcmAudio(ShortArray(1600)), "en", emptyList()) }
    }

    @Test
    fun `stopLive without a session is an error and cancelLive is a no op`() {
        stt.cancelLive()
        expectError(SttErrorCode.OTHER) { stt.stopLive() }
    }
}
