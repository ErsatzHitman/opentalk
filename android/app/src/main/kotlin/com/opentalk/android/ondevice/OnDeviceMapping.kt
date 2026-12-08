package com.opentalk.android.ondevice

import com.opentalk.android.api.OnDeviceMode
import com.opentalk.android.audio.LevelMeter
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import kotlin.math.pow

/**
 * The pure decisions of the on-device recognizer (PLAN 9 `AndroidOnDeviceStt`): language tags, `SpeechRecognizer`
 * error codes, the level of `onRmsChanged`, and which mode a device supports. No framework access, so all of it is
 * unit-tested; [AndroidOnDeviceStt] only wires the results to `SpeechRecognizer`.
 */
object OnDeviceMapping {
    const val PROVIDER = "android-on-device"
    const val MODEL = "speech-recognizer"

    /**
     * FED needs API 33 (`EXTRA_AUDIO_SOURCE`) and an on-device recognizer. There is deliberately no fallback to the
     * default recognition service (usually Google's network recognizer, where `EXTRA_PREFER_OFFLINE` is only a hint):
     * the engine is labelled and recorded as on-device, so audio must never leave the phone through it. Without an
     * on-device recognizer the engine is [OnDeviceMode.UNAVAILABLE] and the cloud engine is the alternative.
     */
    fun decideMode(sdk: Int, onDeviceAvailable: Boolean): OnDeviceMode = when {
        sdk >= 33 && onDeviceAvailable -> OnDeviceMode.FED
        else -> OnDeviceMode.UNAVAILABLE
    }

    /**
     * `SpeechRecognizer` wants a BCP 47 tag ("en-US"). The config holds desktop picker codes: "auto" (and blank) means
     * "let the engine decide" (null), a bare language gets the region the recognizers ship with, and codes that
     * already carry a region pass through.
     */
    fun languageTag(language: String?): String? {
        val code = language?.trim().orEmpty()
        if (code.isEmpty() || code.equals("auto", ignoreCase = true)) return null
        if (code.contains('-') || code.contains('_')) return code.replace('_', '-')
        return DEFAULT_REGION[code.lowercase()] ?: code
    }

    private val DEFAULT_REGION: Map<String, String> = mapOf(
        "af" to "af-ZA", "ar" to "ar-SA", "hy" to "hy-AM", "az" to "az-AZ", "be" to "be-BY", "bs" to "bs-BA",
        "bg" to "bg-BG", "ca" to "ca-ES", "hr" to "hr-HR", "cs" to "cs-CZ", "da" to "da-DK", "nl" to "nl-NL",
        "en" to "en-US", "et" to "et-EE", "fi" to "fi-FI", "fr" to "fr-FR", "gl" to "gl-ES", "de" to "de-DE",
        "el" to "el-GR", "he" to "he-IL", "hi" to "hi-IN", "hu" to "hu-HU", "is" to "is-IS", "id" to "id-ID",
        "it" to "it-IT", "ja" to "ja-JP", "kn" to "kn-IN", "kk" to "kk-KZ", "ko" to "ko-KR", "lv" to "lv-LV",
        "lt" to "lt-LT", "mk" to "mk-MK", "ms" to "ms-MY", "mt" to "mt-MT", "mr" to "mr-IN", "mi" to "mi-NZ",
        "ne" to "ne-NP", "no" to "nb-NO", "fa" to "fa-IR", "pl" to "pl-PL", "pt" to "pt-BR", "ro" to "ro-RO",
        "ru" to "ru-RU", "sr" to "sr-RS", "sk" to "sk-SK", "sl" to "sl-SI", "es" to "es-ES", "sw" to "sw-KE",
        "sv" to "sv-SE", "tl" to "fil-PH", "ta" to "ta-IN", "th" to "th-TH", "tr" to "tr-TR", "uk" to "uk-UA",
        "ur" to "ur-PK", "vi" to "vi-VN", "cy" to "cy-GB", "zh" to "zh-CN",
    )

    // SpeechRecognizer.ERROR_* values (inlined so this class never loads the framework).
    const val ERROR_NETWORK_TIMEOUT = 1
    const val ERROR_NETWORK = 2
    const val ERROR_AUDIO = 3
    const val ERROR_SERVER = 4
    const val ERROR_CLIENT = 5
    const val ERROR_SPEECH_TIMEOUT = 6
    const val ERROR_NO_MATCH = 7
    const val ERROR_RECOGNIZER_BUSY = 8
    const val ERROR_INSUFFICIENT_PERMISSIONS = 9
    const val ERROR_TOO_MANY_REQUESTS = 10
    const val ERROR_SERVER_DISCONNECTED = 11
    const val ERROR_LANGUAGE_NOT_SUPPORTED = 12
    const val ERROR_LANGUAGE_UNAVAILABLE = 13
    const val ERROR_CANNOT_CHECK_SUPPORT = 14
    const val ERROR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS = 15

    /** Maps a `SpeechRecognizer` error code to the STT error vocabulary the controller already understands. */
    fun mapError(code: Int): SttException {
        val detail = "speech recognizer error $code"
        return when (code) {
            ERROR_NETWORK_TIMEOUT -> SttException(SttErrorCode.TIMEOUT, "Speech recognition timed out.", detail)
            ERROR_NETWORK -> SttException(SttErrorCode.UNREACHABLE, "Speech recognition couldn't reach its service.", detail)
            ERROR_AUDIO -> SttException(SttErrorCode.UNAVAILABLE, "Speech recognition couldn't read the microphone.", detail)
            ERROR_SERVER, ERROR_SERVER_DISCONNECTED ->
                SttException(SttErrorCode.UNAVAILABLE, "The speech recognition service is unavailable.", detail)
            ERROR_SPEECH_TIMEOUT, ERROR_NO_MATCH -> SttException(SttErrorCode.NO_SPEECH, "No speech was recognized.", detail)
            ERROR_RECOGNIZER_BUSY -> SttException(SttErrorCode.UNAVAILABLE, "The speech recognizer is busy. Try again.", detail)
            ERROR_INSUFFICIENT_PERMISSIONS ->
                SttException(SttErrorCode.ACCESS_DENIED, "Microphone permission is needed for on-device recognition.", detail)
            ERROR_TOO_MANY_REQUESTS -> SttException(SttErrorCode.RATE_LIMITED, "Too many recognition requests. Try again shortly.", detail)
            ERROR_LANGUAGE_NOT_SUPPORTED, ERROR_LANGUAGE_UNAVAILABLE ->
                SttException(SttErrorCode.NOT_CONFIGURED, "This language isn't available for on-device recognition.", detail)
            ERROR_CANNOT_CHECK_SUPPORT, ERROR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS ->
                SttException(SttErrorCode.UNAVAILABLE, "On-device recognition isn't ready.", detail)
            ERROR_CLIENT -> SttException(SttErrorCode.OTHER, "Speech recognition failed.", detail)
            else -> SttException(SttErrorCode.OTHER, "Speech recognition failed.", detail)
        }
    }

    // `onRmsChanged` reports a device-specific dB figure (about -2 in a quiet room up to about 10 for loud speech),
    // not dBFS. It is spread linearly over -60 .. -14 dBFS (speech RMS 0.02-0.2) and then drawn with the same
    // bar formula as the capture meter, so the LIVE waveform has the look of the FED one.
    private const val RMS_DB_QUIET = -2f
    private const val RMS_DB_LOUD = 10f
    private const val DBFS_QUIET = -60f
    private const val DBFS_LOUD = -14f

    /** Level 0..1 for a `onRmsChanged` value; exactly 0.0 for quiet rooms and for non-finite input. */
    fun rmsDbToLevel(rmsDb: Float): Float {
        if (!rmsDb.isFinite()) return 0f
        val t = ((rmsDb - RMS_DB_QUIET) / (RMS_DB_LOUD - RMS_DB_QUIET)).coerceIn(0f, 1f)
        val dbfs = DBFS_QUIET + t * (DBFS_LOUD - DBFS_QUIET)
        return LevelMeter.barLevel(10f.pow(dbfs / 20f))
    }

    /** Joins the text of the segments of a segmented session with single spaces; blanks are dropped. */
    fun joinSegments(segments: List<String>): String = segments.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")

    /**
     * True when the part of [samples] that was never written to the recognizer (from [written] on) still holds speech:
     * a one-shot recognizer that endpointed at a pause and stopped reading would silently drop it. Trailing silence
     * alone is not a truncation. A frame counts as speech from [SPEECH_RMS] (about -36 dBFS) upward.
     */
    fun unreadSpeech(samples: ShortArray, written: Int, frame: Int = SAMPLE_RATE_FRAME): Boolean {
        var i = written.coerceAtLeast(0)
        while (i < samples.size) {
            val end = minOf(samples.size, i + frame)
            var sum = 0.0
            for (k in i until end) sum += samples[k].toDouble() * samples[k].toDouble()
            if (kotlin.math.sqrt(sum / (end - i)) >= SPEECH_RMS) return true
            i = end
        }
        return false
    }

    private const val SAMPLE_RATE_FRAME = 1_600 // 100 ms at 16 kHz
    private const val SPEECH_RMS = 500.0

    /** First non-blank hypothesis, or "" when the recognizer returned none. */
    fun bestText(results: List<String>?): String = results?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()

    /** Biasing strings for `EXTRA_BIASING_STRINGS`: trimmed, deduplicated, bounded. */
    fun biasingStrings(hints: List<String>, max: Int = MAX_BIASING_STRINGS): List<String> =
        hints.map { it.trim() }.filter { it.isNotEmpty() && it.length <= MAX_BIASING_LENGTH }.distinct().take(max)

    const val MAX_BIASING_STRINGS = 100
    private const val MAX_BIASING_LENGTH = 80
}
