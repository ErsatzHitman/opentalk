package com.opentalk.android.model

enum class LlmProviderId(val wire: String, val displayName: String) {
    OPENAI("openai", "OpenAI"), ANTHROPIC("anthropic", "Anthropic"), GEMINI("gemini", "Gemini"), GROQ("groq", "Groq"),
    OPENROUTER("openrouter", "OpenRouter"), CUSTOM("custom", "Custom"), AZURE_OPENAI("azure-openai", "Azure OpenAI"),
    BEDROCK("bedrock", "AWS Bedrock"), VERTEX("vertex", "Google Vertex AI");

    companion object {
        fun fromWire(s: String): LlmProviderId? = entries.firstOrNull { it.wire == s }
    }
}

enum class LlmTask(val wire: String) { CLEANUP("cleanup"), REWRITE("rewrite"), GUIDED_REWRITE("guided") }

sealed class LlmError {
    data object NotConfigured : LlmError()
    data object Timeout : LlmError()
    data class Http(val status: Int, val detail: String) : LlmError()
    data class Network(val message: String) : LlmError()
    data class InvalidOutput(val message: String) : LlmError()
}

class LlmException(val error: LlmError) : Exception(error.toString())
