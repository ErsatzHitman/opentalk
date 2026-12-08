package com.opentalk.android.model

data class InsertOptions(val smartSpacing: Boolean, val keepInClipboard: Boolean, val target: TargetApp?)

/**
 * INSERT_UNVERIFIED: SET_TEXT returned true but the node did not change within 250 ms. The text is on the
 * clipboard, PASTE was NOT attempted (it could double-insert).
 */
enum class CopyReason { NO_TEXT_FIELD, SERVICE_DISABLED, SENSITIVE_FIELD, INSERT_FAILED, INSERT_UNVERIFIED, AUTO_PASTE_OFF }

sealed interface InsertResult {
    data class Inserted(val packageName: String?, val method: Method) : InsertResult {
        enum class Method {
            SET_TEXT,
            PASTE,

            /** Typed by the OpenTalk voice keyboard (InputConnection.commitText). */
            COMMIT,

            /** Handed back to the app that asked for speech input (`RecognizerIntent.ACTION_RECOGNIZE_SPEECH`). */
            RESULT,
        }
    }

    data class CopiedOnly(val reason: CopyReason) : InsertResult
    data object ClipboardFailed : InsertResult
}
