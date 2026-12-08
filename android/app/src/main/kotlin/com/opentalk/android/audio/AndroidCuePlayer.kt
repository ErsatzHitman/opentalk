package com.opentalk.android.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.opentalk.android.api.CuePlayer
import com.opentalk.android.util.OtLog
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Start / stop cues over `AudioTrack` (PLAN 9). [CueSynth] renders both cues once (lazily, on the cue thread); each is a
 * `MODE_STATIC` track (`USAGE_ASSISTANCE_SONIFICATION`, `CONTENT_TYPE_SONIFICATION`). One cue plays at a time: a new one
 * cuts off the one still sounding. Both `play*` calls return at once. The cue thread plays what it is sent, in order.
 *
 * The cue is not played on cancel or error (the controller simply does not call it). [enabled] lets a caller that holds
 * the config gate the cues on `audio_cues`; `AppGraph` passes none, so the dictation controller is the single gate (on
 * the config snapshot of the session, the same one that sets the start-cue discard window).
 */
class AndroidCuePlayer(
    @Suppress("unused") private val context: Context,
    private val enabled: () -> Boolean = { true },
) : CuePlayer {
    override val startDurationMs: Long = CueSynth.startDurationMs

    private val lock = Any()
    private var executor: ExecutorService? = null
    private var released = false
    private var start: AudioTrack? = null
    private var stop: AudioTrack? = null

    override fun playStart() = post { play(startTrack()) }

    override fun playStop() = post { play(stopTrack()) }

    override fun release() {
        val ex = synchronized(lock) {
            released = true
            executor.also { executor = null }
        }
        if (ex == null) return
        try {
            ex.execute { freeTracks() }
        } catch (_: RejectedExecutionException) {
            // already shut down
        }
        ex.shutdown()
    }

    private fun post(job: () -> Unit) {
        if (!enabled()) return
        val ex = synchronized(lock) {
            if (released) return
            executor ?: Executors.newSingleThreadExecutor { r -> Thread(r, "cue-player").apply { isDaemon = true } }.also { executor = it }
        }
        try {
            ex.execute {
                try {
                    job()
                } catch (e: RuntimeException) {
                    OtLog.w(TAG, "cue playback failed", e)
                }
            }
        } catch (_: RejectedExecutionException) {
            // released concurrently
        }
    }

    // --- cue thread only -----------------------------------------------------------------------------------

    private fun startTrack(): AudioTrack? = start ?: buildTrack(CueSynth.startCue()).also { start = it }

    private fun stopTrack(): AudioTrack? = stop ?: buildTrack(CueSynth.stopCue()).also { stop = it }

    private fun play(track: AudioTrack?) {
        if (track == null) return
        for (other in listOf(start, stop)) {
            if (other != null && other !== track && other.playState == AudioTrack.PLAYSTATE_PLAYING) other.stop()
        }
        if (track.playState != AudioTrack.PLAYSTATE_STOPPED) track.stop()
        track.reloadStaticData() // rewind the static buffer so the cue can sound again
        track.play()
    }

    private fun freeTracks() {
        for (t in listOf(start, stop)) {
            try {
                t?.release()
            } catch (_: RuntimeException) {
                // nothing to do
            }
        }
        start = null
        stop = null
    }

    private fun buildTrack(samples: ShortArray): AudioTrack? {
        return try {
            val bytes = samples.size * 2
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(CueSynth.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(bytes)
                .build()
            if (track.write(samples, 0, samples.size) != samples.size) {
                track.release()
                null
            } else {
                track
            }
        } catch (e: UnsupportedOperationException) {
            OtLog.w(TAG, "cannot create the cue track", e)
            null
        } catch (e: IllegalArgumentException) {
            OtLog.w(TAG, "cannot create the cue track", e)
            null
        }
    }

    private companion object {
        const val TAG = "CuePlayer"
    }
}
