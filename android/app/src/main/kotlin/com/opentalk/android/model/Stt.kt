package com.opentalk.android.model

enum class SttProviderId(val wire: String, val displayName: String, val selfHosted: Boolean = false) {
    OPENAI("openai", "OpenAI"), GROQ("groq", "Groq"), XAI("xai", "xAI"), MISTRAL("mistral", "Mistral"),
    GEMINI("gemini", "Gemini"), DEEPGRAM("deepgram", "Deepgram"), ASSEMBLYAI("assemblyai", "AssemblyAI"),
    CORTI("corti", "Corti"), TINFOIL("tinfoil", "Tinfoil"), OPENROUTER("openrouter", "OpenRouter"),
    CUSTOM("custom", "Your server", selfHosted = true);

    companion object {
        fun fromWire(s: String): SttProviderId? = entries.firstOrNull { it.wire == s }
    }
}

data class SttOptions(val model: String, val language: String?, val hints: List<String>, val timeoutMs: Long)

/** Corti: apiKey = client id, extra[client_secret|environment|tenant]. */
data class SttCredentials(val apiKey: String?, val extra: Map<String, String> = emptyMap())

data class Transcript(val text: String, val detectedLanguage: String?, val provider: String, val model: String)

enum class SttErrorCode {
    AUTH_FAILED, QUOTA_EXHAUSTED, ACCESS_DENIED, RATE_LIMITED, MODEL_NOT_FOUND, PAYLOAD_TOO_LARGE,
    BAD_REQUEST, TIMEOUT, UNAVAILABLE, UNREACHABLE, NO_SPEECH, STREAMING_ONLY, NOT_CONFIGURED, CANCELLED, OTHER,
}

class SttException(
    val code: SttErrorCode,
    val userMessage: String,
    val detail: String = "",
    val status: Int? = null,
) : Exception(userMessage)
