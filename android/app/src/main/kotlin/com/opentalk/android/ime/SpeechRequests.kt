package com.opentalk.android.ime

/**
 * A speech request from another app (`RecognizerIntent.ACTION_RECOGNIZE_SPEECH`, e.g. a keyboard's or a search box's
 * microphone button): while one is open, a finished dictation is handed to [deliver] instead of being inserted.
 */
class SpeechRequest(val callerPackage: String?, val deliver: (String) -> Unit)

object SpeechRequests {
    @Volatile
    var active: SpeechRequest? = null
}
