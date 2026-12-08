package com.opentalk.android.ondevice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import com.opentalk.android.api.OnDeviceMode
import com.opentalk.android.api.OnDeviceStt
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.SAMPLE_RATE
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import com.opentalk.android.model.Transcript
import com.opentalk.android.util.OtLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * `SpeechRecognizer` based on-device engine (PLAN 9, D9). No key and no model shipped.
 *
 *  - **FED** (API 33+ with an on-device recognizer): our own PCM is piped to the recognizer through
 *    `EXTRA_AUDIO_SOURCE`, so there is one capture path and Retry still works ([transcribe]).
 *  - **LIVE** (any API with a recognition service): the recognizer owns the microphone and endpoints by itself at a
 *    silence gap. The first of end-of-speech / results / error calls `onEnded` once ([startLive]); [stopLive] returns
 *    the text (already there after `onEnded`, otherwise it waits at most 3 s). No audio is kept, so no Retry.
 *
 * Every `SpeechRecognizer` call runs on the main thread (the framework requires it) and is bridged to suspend
 * functions. Dictated text is never logged.
 */
class AndroidOnDeviceStt(context: Context) : OnDeviceStt {
    private val ctx: Context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    override val mode: OnDeviceMode
        get() {
            val onDevice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && onDeviceAvailable()
            return OnDeviceMapping.decideMode(Build.VERSION.SDK_INT, onDevice, recognitionAvailable())
        }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun onDeviceAvailable(): Boolean = try {
        SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)
    } catch (_: RuntimeException) {
        false
    }

    private fun recognitionAvailable(): Boolean = try {
        SpeechRecognizer.isRecognitionAvailable(ctx)
    } catch (_: RuntimeException) {
        false
    }

    private fun unavailable() = SttException(SttErrorCode.NOT_CONFIGURED, "Speech recognition isn't available on this device.")

    // --- FED -----------------------------------------------------------------------------------------------

    override suspend fun transcribe(audio: PcmAudio, language: String?, hints: List<String>): Transcript {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || mode != OnDeviceMode.FED) throw unavailable()
        val text = wrapFailures { fed(audio, language, hints) }
        return Transcript(text, detectedLanguage = null, provider = OnDeviceMapping.PROVIDER, model = OnDeviceMapping.MODEL)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private suspend fun fed(audio: PcmAudio, language: String?, hints: List<String>): String {
        val state = RecognitionState()
        val pipe = ParcelFileDescriptor.createPipe()
        val readSide = pipe[0]
        val writeSide = pipe[1]
        var recognizer: SpeechRecognizer? = null
        try {
            val intent = baseIntent(language)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readSide)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
            val bias = OnDeviceMapping.biasingStrings(hints)
            if (bias.isNotEmpty()) intent.putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(bias))
            return coroutineScope {
                withContext(Dispatchers.Main) {
                    recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx).also {
                        it.setRecognitionListener(listener(state))
                        it.startListening(intent)
                    }
                }
                launch(Dispatchers.IO) { pump(audio, writeSide) }
                state.awaitText(fedTimeoutMs(audio))
            }
        } finally {
            closeQuietly(writeSide)
            closeQuietly(readSide)
            destroy(recognizer)
        }
    }

    private fun fedTimeoutMs(audio: PcmAudio): Long = maxOf(MIN_FED_TIMEOUT_MS, audio.durationMs * 2 + 10_000)

    /** Streams the PCM (little endian) into the pipe, then closes the write end so the recognizer sees end of audio. */
    private fun pump(audio: PcmAudio, writeSide: ParcelFileDescriptor) {
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(writeSide).use { out ->
                val chunk = ByteBuffer.allocate(PIPE_CHUNK_SAMPLES * 2).order(ByteOrder.LITTLE_ENDIAN)
                var i = 0
                val samples = audio.samples
                while (i < samples.size) {
                    chunk.clear()
                    val n = minOf(PIPE_CHUNK_SAMPLES, samples.size - i)
                    for (k in 0 until n) chunk.putShort(samples[i + k])
                    out.write(chunk.array(), 0, n * 2)
                    i += n
                }
            }
        } catch (e: java.io.IOException) {
            // the recognizer closed its end (it finished early or failed); its outcome decides
            OtLog.d(TAG, "audio pipe closed by the recognizer")
        }
    }

    // --- LIVE ----------------------------------------------------------------------------------------------

    private class Live(val recognizer: SpeechRecognizer, val state: RecognitionState)

    @Volatile
    private var live: Live? = null
    private val generation = AtomicLong()

    override suspend fun startLive(language: String?, hints: List<String>, onLevel: (Float) -> Unit, onEnded: () -> Unit) {
        if (mode == OnDeviceMode.UNAVAILABLE) throw unavailable()
        cancelLive()
        val gen = generation.get()
        val state = RecognitionState(onEnded, onLevel)
        val intent = baseIntent(language).putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        val session = wrapFailures {
            withContext(Dispatchers.Main) {
                val r = SpeechRecognizer.createSpeechRecognizer(ctx)
                try {
                    r.setRecognitionListener(listener(state))
                    r.startListening(intent)
                } catch (e: RuntimeException) {
                    destroyNow(r)
                    throw e
                }
                Live(r, state)
            }
        }
        if (generation.get() != gen) { // cancelLive() ran while the recognizer was being created
            state.cancel()
            destroy(session.recognizer)
            return
        }
        live = session
        // Return once the recognizer is listening, so the controller's start cue does not play over a cold start.
        if (!state.awaitReady(READY_WAIT_MS)) OtLog.w(TAG, "the recognizer was not ready after $READY_WAIT_MS ms")
    }

    override suspend fun stopLive(): String {
        val s = live ?: throw SttException(SttErrorCode.OTHER, "No speech recognition is running.")
        try {
            if (!s.state.hasEnded) {
                withContext(Dispatchers.Main) {
                    try {
                        s.recognizer.stopListening()
                    } catch (e: RuntimeException) {
                        OtLog.w(TAG, "stopListening failed", e)
                    }
                }
            }
            return s.state.awaitText(STOP_WAIT_MS)
        } finally {
            if (live === s) live = null
            s.state.cancel()
            withContext(NonCancellable) { destroyOnMain(s.recognizer) }
        }
    }

    override fun cancelLive() {
        generation.incrementAndGet()
        val s = live ?: return
        live = null
        s.state.cancel()
        main.post { destroyNow(s.recognizer) }
    }

    // --- shared --------------------------------------------------------------------------------------------

    private fun baseIntent(language: String?): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        .also { intent -> OnDeviceMapping.languageTag(language)?.let { intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, it) } }

    private fun listener(state: RecognitionState) = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = state.onReadyForSpeech()
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) = state.onRms(rmsdB)
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() = state.onEndOfSpeech()
        override fun onError(error: Int) = state.onError(error)
        override fun onResults(results: Bundle?) =
            state.onResults(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION))

        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private suspend fun destroyOnMain(r: SpeechRecognizer) {
        withContext(Dispatchers.Main) { destroyNow(r) }
    }

    /** Destroys [r] on the main thread without suspending (callers may be in `finally` of a cancelled coroutine). */
    private fun destroy(r: SpeechRecognizer?) {
        if (r == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) destroyNow(r) else main.post { destroyNow(r) }
    }

    private fun destroyNow(r: SpeechRecognizer) {
        try {
            r.cancel()
            r.destroy()
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "destroying the recognizer failed", e)
        }
    }

    private fun closeQuietly(fd: ParcelFileDescriptor) {
        try {
            fd.close()
        } catch (_: java.io.IOException) {
            // already closed
        }
    }

    /** Anything the framework throws (bind failures, security, I/O) becomes an [SttException] the controller can show. */
    private inline fun <T> wrapFailures(block: () -> T): T = try {
        block()
    } catch (e: SttException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        OtLog.w(TAG, "speech recognizer failed", e)
        throw SttException(SttErrorCode.OTHER, "Speech recognition failed.", e.javaClass.simpleName)
    }

    private companion object {
        const val TAG = "OnDeviceStt"
        const val READY_WAIT_MS = 3_000L
        const val STOP_WAIT_MS = 3_000L
        const val MIN_FED_TIMEOUT_MS = 20_000L
        const val PIPE_CHUNK_SAMPLES = 4_096
    }
}
