package com.opentalk.android.engine

import com.opentalk.android.api.CaptureFailure
import com.opentalk.android.model.CopyReason
import com.opentalk.android.model.LlmError
import com.opentalk.android.model.MicEnsureResult
import com.opentalk.android.model.SttException
import com.opentalk.android.model.Toast
import com.opentalk.android.model.ToastKind

/**
 * Toast titles are exact desktop strings, English constants (PLAN 6.5 / 4.11). The API below is FROZEN; Package 5
 * implements the bodies (the P0 stubs return a generic error toast with the right title where it is trivial).
 * All functions return `Toast(id = 0, ...)`; the controller assigns ids.
 */
@Suppress("UNUSED_PARAMETER") // P0 stub bodies ignore most arguments
object ToastCatalog {
    const val COPIED = "Copied"
    const val NO_SPEECH = "We didn't catch that"
    const val MIC_UNAVAILABLE = "Microphone unavailable"
    const val GENERIC = "Something went wrong"
    const val CANT_PASTE = "Couldn't paste"
    const val LIMIT = "Recording limit reached"
    const val NOTHING_TO_REWRITE = "Nothing to rewrite"
    const val OPEN_APP_FOR_MIC = "Open OpenTalk to enable the microphone"
    const val ENABLE_ACCESSIBILITY = "Turn on accessibility to paste"
    const val MIC_PERMISSION = "Allow microphone access"

    private fun error(title: String, canRetry: Boolean = false) = Toast(0, ToastKind.Error(canRetry), title, null, 4000)

    fun copied(): Toast = Toast(0, ToastKind.Copied, COPIED, null, 1600)

    /** Title per 6.5; NOT_CONFIGURED and AUTH_FAILED get action = OpenRoute(Routes.STT) and no retry arrow. */
    fun sttFailure(e: SttException, providerName: String, canRetry: Boolean): Toast = error(GENERIC, canRetry)

    /** "Add your {Provider} key" / "Set up speech-to-text"; action = OpenRoute(Routes.STT). */
    fun preflightFailure(e: SttException, providerName: String): Toast = error(GENERIC)

    /** The rewrite_card titles of 6.5; action = OpenRoute(Routes.CLEANUP) for NotConfigured and HTTP 401/403. */
    fun rewriteFallback(e: LlmError): Toast = error(GENERIC)

    /** MIC_UNAVAILABLE + detail; NO_PERMISSION -> MIC_PERMISSION, action = OpenRoute(Routes.ONBOARDING). */
    fun captureFailure(f: CaptureFailure): Toast = error(MIC_UNAVAILABLE)

    /** Null for READY; NEEDS_APP_OPEN -> OPEN_APP_FOR_MIC, action = OpenRoute(Routes.HOME). */
    fun micEnsure(r: MicEnsureResult): Toast? = if (r == MicEnsureResult.READY) null else error(OPEN_APP_FOR_MIC)

    /**
     * Null for NO_TEXT_FIELD, INSERT_UNVERIFIED, AUTO_PASTE_OFF (those show only COPIED); SERVICE_DISABLED ->
     * ENABLE_ACCESSIBILITY (action OpenRoute(Routes.ONBOARDING)); SENSITIVE_FIELD / INSERT_FAILED -> CANT_PASTE.
     */
    fun pasteProblem(reason: CopyReason): Toast? = when (reason) {
        CopyReason.NO_TEXT_FIELD, CopyReason.INSERT_UNVERIFIED, CopyReason.AUTO_PASTE_OFF -> null
        CopyReason.SERVICE_DISABLED -> error(ENABLE_ACCESSIBILITY)
        CopyReason.SENSITIVE_FIELD, CopyReason.INSERT_FAILED -> error(CANT_PASTE)
    }

    fun noSpeech(): Toast = error(NO_SPEECH)
    fun nothingToRewrite(): Toast = error(NOTHING_TO_REWRITE)
    fun recordingLimit(): Toast = error(LIMIT)
    fun generic(): Toast = error(GENERIC)
}
