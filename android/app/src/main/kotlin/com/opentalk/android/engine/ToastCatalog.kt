package com.opentalk.android.engine

import com.opentalk.android.api.CaptureFailure
import com.opentalk.android.model.CopyReason
import com.opentalk.android.model.LlmError
import com.opentalk.android.model.MicEnsureResult
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import com.opentalk.android.model.SttProviderId
import com.opentalk.android.model.Toast
import com.opentalk.android.model.ToastAction
import com.opentalk.android.model.ToastKind
import com.opentalk.android.util.Routes

/**
 * Toast titles are exact desktop strings, English constants (PLAN 6.5 / 4.11): no `Context`, so JVM tests assert the
 * exact text and the capsule draws [Toast.title] directly. Detail text goes to the log and to content descriptions,
 * never into the capsule. Every function returns `Toast(id = 0, ...)`; the controller assigns ids.
 */
object ToastCatalog {
    const val COPIED = "Copied"
    const val NO_SPEECH = "We didn't catch that"
    const val MIC_UNAVAILABLE = "Microphone unavailable"
    const val GENERIC = "Something went wrong"
    const val CANT_PASTE = "Couldn't paste"
    const val LIMIT = "Recording limit reached"
    const val NOTHING_TO_REWRITE = "Nothing to rewrite"
    const val OPEN_APP_FOR_MIC = "Open OpenTalk to enable the microphone"
    const val ENABLE_ACCESSIBILITY = "Copied: turn on typing to insert"
    const val MIC_PERMISSION = "Allow microphone access"

    private const val COPIED_HOLD_MS = 1600L
    private const val ERROR_HOLD_MS = 4000L

    // Stt titles (desktop `error_title`).
    private const val CHECK_KEY = "Check your API key"
    private const val OUT_OF_CREDITS = "Out of credits"
    private const val RATE_LIMITED = "Rate limited"
    private const val ACCESS_DENIED = "Access denied"
    private const val MODEL_NOT_FOUND = "Model not found"
    private const val TOO_LONG = "Recording too long"
    private const val CONNECTION = "Connection problem"
    private const val SET_UP_STT = "Set up speech-to-text"
    private const val FAILED = "Transcription failed"
    const val ON_DEVICE_UNAVAILABLE = "Speech recognition unavailable"

    // Rewrite fallbacks (desktop `rewrite_card`).
    private const val PASTED = "Pasted your text as dictated."
    private const val REWRITE_NO_KEY = "Add an AI key to rewrite"
    private const val REWRITE_TIMEOUT = "Rewrite timed out"
    private const val CHECK_AI_KEY = "Check your AI key"
    private const val AI_RATE_LIMITED = "AI provider rate limited"
    private const val AI_UNREACHABLE = "AI provider unreachable"
    private const val REWRITE_INVALID = "Rewrite didn't look right"

    private fun error(
        title: String,
        detail: String? = null,
        canRetry: Boolean = false,
        action: ToastAction? = null,
    ) = Toast(0, ToastKind.Error(canRetry), title, detail, ERROR_HOLD_MS, action)

    fun copied(): Toast = Toast(0, ToastKind.Copied, COPIED, null, COPIED_HOLD_MS)

    /** Title per 6.5; NOT_CONFIGURED and AUTH_FAILED get action = OpenRoute(Routes.STT) and no retry arrow. */
    fun sttFailure(e: SttException, providerName: String, canRetry: Boolean): Toast {
        val opensSettings = e.code == SttErrorCode.NOT_CONFIGURED || e.code == SttErrorCode.AUTH_FAILED
        val detail = e.userMessage.ifBlank { providerName.takeIf { it.isNotBlank() } }
        if (opensSettings) return error(sttTitle(e.code), detail, canRetry = false, action = ToastAction.OpenRoute(Routes.STT))
        return error(sttTitle(e.code), detail, canRetry = canRetry, action = if (canRetry) ToastAction.Retry else null)
    }

    /** "Add your {Provider} key" / "Set up speech-to-text"; action = OpenRoute(Routes.STT). */
    fun preflightFailure(e: SttException, providerName: String): Toast {
        val selfHosted = providerName.isBlank() || providerName == SttProviderId.CUSTOM.displayName ||
            providerName.equals(SttProviderId.CUSTOM.wire, ignoreCase = true)
        val route = ToastAction.OpenRoute(Routes.STT)
        if (selfHosted) {
            return error(SET_UP_STT, "Enter your server address in Settings > Speech-to-Text.", action = route)
        }
        return error("Add your $providerName key", "Open Settings > Speech-to-Text to add it.", action = route)
    }

    /** The on-device engine is selected but this phone has no speech recognizer; action = OpenRoute(Routes.STT) to pick another engine. */
    fun onDeviceUnavailable(): Toast = error(
        ON_DEVICE_UNAVAILABLE,
        "This phone has no speech recognizer for the on-device engine. Pick another engine in Settings > Speech-to-Text.",
        action = ToastAction.OpenRoute(Routes.STT),
    )

    /** The rewrite_card titles of 6.5; action = OpenRoute(Routes.CLEANUP) for NotConfigured and HTTP 401/403. */
    fun rewriteFallback(e: LlmError): Toast {
        val cleanup = ToastAction.OpenRoute(Routes.CLEANUP)
        return when (e) {
            LlmError.NotConfigured ->
                error(REWRITE_NO_KEY, "Pasted your text as dictated. Add a key in Settings.", action = cleanup)
            LlmError.Timeout -> error(REWRITE_TIMEOUT, PASTED)
            is LlmError.Http -> when (e.status) {
                401, 403 -> error(CHECK_AI_KEY, PASTED, action = cleanup)
                429 -> error(AI_RATE_LIMITED, PASTED)
                else -> error(AI_UNREACHABLE, PASTED)
            }
            is LlmError.Network -> error(AI_UNREACHABLE, PASTED)
            is LlmError.InvalidOutput -> error(REWRITE_INVALID, PASTED)
        }
    }

    /** MIC_UNAVAILABLE + detail; NO_PERMISSION -> MIC_PERMISSION, action = OpenRoute(Routes.ONBOARDING). */
    fun captureFailure(f: CaptureFailure): Toast = when (f) {
        CaptureFailure.START_FAILED -> error(MIC_UNAVAILABLE, "The microphone could not be started. Another app may be using it.")
        CaptureFailure.TIMEOUT -> error(MIC_UNAVAILABLE, "The microphone took too long to start. Try again.")
        CaptureFailure.SILENCED ->
            error(MIC_UNAVAILABLE, "Android blocked the microphone. Open OpenTalk once to re-enable it.")
        CaptureFailure.NO_PERMISSION ->
            error(MIC_PERMISSION, "OpenTalk needs the microphone permission.", action = ToastAction.OpenRoute(Routes.ONBOARDING))
    }

    /** Null for READY; NEEDS_APP_OPEN -> OPEN_APP_FOR_MIC, action = OpenRoute(Routes.HOME). */
    fun micEnsure(r: MicEnsureResult): Toast? = when (r) {
        MicEnsureResult.READY -> null
        MicEnsureResult.NEEDS_APP_OPEN -> error(
            OPEN_APP_FOR_MIC,
            "Android did not allow the microphone service to start from the background.",
            action = ToastAction.OpenRoute(Routes.HOME),
        )
        MicEnsureResult.NO_PERMISSION ->
            error(MIC_PERMISSION, "OpenTalk needs the microphone permission.", action = ToastAction.OpenRoute(Routes.ONBOARDING))
    }

    /**
     * Null for NO_TEXT_FIELD, INSERT_UNVERIFIED, AUTO_PASTE_OFF (those show only COPIED); SERVICE_DISABLED ->
     * ENABLE_ACCESSIBILITY (action OpenRoute(Routes.ONBOARDING)); SENSITIVE_FIELD / INSERT_FAILED -> CANT_PASTE.
     */
    fun pasteProblem(reason: CopyReason): Toast? = when (reason) {
        CopyReason.NO_TEXT_FIELD, CopyReason.INSERT_UNVERIFIED, CopyReason.AUTO_PASTE_OFF -> null
        CopyReason.SERVICE_DISABLED -> error(
            ENABLE_ACCESSIBILITY,
            "To type dictations straight into the app, turn on the OpenTalk keyboard or automatic typing.",
            action = ToastAction.OpenRoute(Routes.ONBOARDING),
        )
        CopyReason.SENSITIVE_FIELD -> error(CANT_PASTE, "The focused field is sensitive, so the text was only copied.")
        CopyReason.INSERT_FAILED -> error(CANT_PASTE, "The app refused the text, so it was only copied.")
    }

    fun noSpeech(): Toast = error(NO_SPEECH)

    fun nothingToRewrite(): Toast = error(NOTHING_TO_REWRITE, "Say your message first, then the rewrite phrase.")

    fun recordingLimit(): Toast = error(
        LIMIT,
        "OpenTalk stops a recording after 5 minutes; everything up to then was transcribed.",
    )

    fun generic(): Toast = error(GENERIC)

    private fun sttTitle(code: SttErrorCode): String = when (code) {
        SttErrorCode.AUTH_FAILED -> CHECK_KEY
        SttErrorCode.QUOTA_EXHAUSTED -> OUT_OF_CREDITS
        SttErrorCode.RATE_LIMITED -> RATE_LIMITED
        SttErrorCode.ACCESS_DENIED -> ACCESS_DENIED
        SttErrorCode.MODEL_NOT_FOUND -> MODEL_NOT_FOUND
        SttErrorCode.PAYLOAD_TOO_LARGE -> TOO_LONG
        SttErrorCode.TIMEOUT, SttErrorCode.UNAVAILABLE, SttErrorCode.UNREACHABLE -> CONNECTION
        SttErrorCode.NOT_CONFIGURED -> SET_UP_STT
        SttErrorCode.BAD_REQUEST, SttErrorCode.NO_SPEECH, SttErrorCode.STREAMING_ONLY,
        SttErrorCode.CANCELLED, SttErrorCode.OTHER,
        -> FAILED
    }
}
