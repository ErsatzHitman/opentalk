package com.opentalk.android.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import com.opentalk.android.api.MediaFocus
import com.opentalk.android.util.OtLog

/**
 * `AUDIOFOCUS_GAIN_TRANSIENT` while recording (PLAN 9): other media pauses (or ducks) while the user dictates and resumes
 * when focus is abandoned. The request is `USAGE_MEDIA` + `CONTENT_TYPE_SPEECH`, never accepts delayed gain, and its
 * listener ignores every change (losing focus must not interrupt a recording). Thread-safe; both calls are idempotent.
 */
class AudioFocusMediaFocus(context: Context) : MediaFocus {
    private val audioManager: AudioManager? = context.applicationContext.getSystemService(AudioManager::class.java)
    private val lock = Any()
    private var request: AudioFocusRequest? = null

    override fun acquire(): Boolean {
        val am = audioManager ?: return false
        synchronized(lock) {
            if (request != null) return true
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener { /* ignored on purpose */ }
                .build()
            val granted = try {
                am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } catch (e: RuntimeException) {
                OtLog.w(TAG, "audio focus request failed", e)
                false
            }
            if (granted) request = req
            return granted
        }
    }

    override fun release() {
        val am = audioManager ?: return
        val req = synchronized(lock) { request.also { request = null } } ?: return
        try {
            am.abandonAudioFocusRequest(req)
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "abandoning audio focus failed", e)
        }
    }

    private companion object {
        const val TAG = "MediaFocus"
    }
}
