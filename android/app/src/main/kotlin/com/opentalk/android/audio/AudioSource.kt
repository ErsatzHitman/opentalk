package com.opentalk.android.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.opentalk.android.util.OtLog
import kotlin.math.max

/**
 * Hardware seam of the capture layer (PLAN 9): everything `AudioRecord` does sits behind this interface, so every
 * non-hardware decision of [AudioRecordCapture] (leading discard, cap, device loss, silence probe, rate fallback) is
 * unit-tested with a fake. Implementations are used from two threads (the reader and the thread that stops or
 * releases the source), so [stop] must unblock a pending [read].
 */
interface AudioSource {
    /** Actual rate of the samples [read] returns (the capture layer converts to 16 kHz when it differs). */
    val sampleRate: Int

    /** False for injected audio: it bypasses the OS silencing, and a file may legitimately start with digital silence. */
    val silenceProbeApplies: Boolean get() = true

    /** Starts delivering audio. May block in the audio HAL; throws when the recorder cannot start. */
    fun start()

    /**
     * Blocks until audio is available and copies up to [size] samples into [buffer] at [offset]. Returns the sample
     * count (> 0), 0 when nothing was available, or a negative error code ([ERROR_DEAD_OBJECT] = the device is gone).
     */
    fun read(buffer: ShortArray, offset: Int, size: Int): Int

    /** Stops delivering and unblocks a pending [read]. Idempotent. */
    fun stop()

    /** Frees the recorder. Idempotent; implies [stop]. */
    fun release()

    /** `AudioRecordingConfiguration.isClientSilenced` for this recorder (API 29). */
    fun isClientSilenced(): Boolean = false

    companion object {
        // The values of AudioRecord.ERROR* (inlined here so pure code never touches the framework class).
        const val ERROR = -1
        const val ERROR_BAD_VALUE = -2
        const val ERROR_INVALID_OPERATION = -3
        const val ERROR_DEAD_OBJECT = -6
    }
}

/**
 * Opens an [AudioSource] at [rate] Hz. Returns null when no recorder can be created at that rate (the capture layer
 * then tries the next fallback rate). Throws [SecurityException] when RECORD_AUDIO is not granted.
 * [deviceId] is an `AudioDeviceInfo.id`; an unknown id falls back to the default device.
 */
fun interface AudioSourceFactory {
    fun open(rate: Int, deviceId: Int?): AudioSource?
}

/** Production [AudioSource] over `AudioRecord` (PLAN 9). */
class AudioRecordSource private constructor(
    private val ctx: Context,
    private val record: AudioRecord,
    override val sampleRate: Int,
) : AudioSource {
    @Volatile
    private var released = false

    override fun start() {
        record.startRecording()
        check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "recorder did not start" }
    }

    override fun read(buffer: ShortArray, offset: Int, size: Int): Int =
        if (released) AudioSource.ERROR_INVALID_OPERATION else record.read(buffer, offset, size)

    override fun stop() {
        if (released) return
        try {
            record.stop()
        } catch (_: IllegalStateException) {
            // never started or already stopped
        }
    }

    override fun release() {
        if (released) return
        stop()
        released = true
        record.release()
    }

    override fun isClientSilenced(): Boolean {
        if (released) return false
        return try {
            val am = ctx.getSystemService(AudioManager::class.java) ?: return false
            val session = record.audioSessionId
            am.activeRecordingConfigurations.any { it.clientAudioSessionId == session && it.isClientSilenced }
        } catch (_: RuntimeException) {
            false
        }
    }

    /** Creates [AudioRecordSource]s: VOICE_RECOGNITION first, MIC when that does not initialise. */
    class Factory(context: Context) : AudioSourceFactory {
        private val ctx = context.applicationContext

        // The RECORD_AUDIO grant is checked right below; AudioRecord then cannot throw SecurityException.
        @SuppressLint("MissingPermission")
        override fun open(rate: Int, deviceId: Int?): AudioSource? {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("RECORD_AUDIO is not granted")
            }
            val minBuffer = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuffer <= 0) return null // ERROR_BAD_VALUE / ERROR: this rate is not supported
            val bufferBytes = max(minBuffer, 4 * (rate / 50) * 2) // at least four 20 ms chunks
            val record = create(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, bufferBytes)
                ?: create(MediaRecorder.AudioSource.MIC, rate, bufferBytes)
                ?: return null
            if (deviceId != null) applyPreferredDevice(record, deviceId)
            return AudioRecordSource(ctx, record, rate)
        }

        @SuppressLint("MissingPermission") // checked in open()
        private fun create(source: Int, rate: Int, bufferBytes: Int): AudioRecord? {
            val r = try {
                AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes)
            } catch (e: IllegalArgumentException) {
                OtLog.w(TAG, "AudioRecord rejected source $source at $rate Hz", e)
                return null
            } catch (e: UnsupportedOperationException) {
                OtLog.w(TAG, "AudioRecord unsupported for source $source at $rate Hz", e)
                return null
            }
            if (r.state == AudioRecord.STATE_INITIALIZED) return r
            r.release()
            return null
        }

        private fun applyPreferredDevice(record: AudioRecord, deviceId: Int) {
            val am = ctx.getSystemService(AudioManager::class.java)
            val device: AudioDeviceInfo? = am?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.firstOrNull { it.id == deviceId }
            if (device == null) {
                OtLog.w(TAG, "preferred input device $deviceId is not present; using the default")
            } else if (!record.setPreferredDevice(device)) {
                OtLog.w(TAG, "input device $deviceId refused; using the default")
            }
        }
    }

    private companion object {
        const val TAG = "AudioRecordSource"
    }
}
