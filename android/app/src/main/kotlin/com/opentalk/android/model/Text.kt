package com.opentalk.android.model

sealed class RewriteState {
    data object None : RewriteState()
    data object Done : RewriteState()
    data object Skipped : RewriteState()
    data class Failed(val error: LlmError) : RewriteState()
    data object NothingToRewrite : RewriteState()
}

data class CleanedText(
    val raw: String,
    val text: String,
    val aiCleaned: Boolean,
    val cleanupError: LlmError?,
    val cleanupMs: Long,
    val rewrite: RewriteState,
    val rewriteMs: Long,
    val original: String?,   // original = body before rewrite
)

data class RewriteDetection(val kind: Kind, val body: String, val instructions: String?, val phraseProblem: String?) {
    enum class Kind { NO_MATCH, ONLY_PHRASE, MATCH }
}

data class ValidationResult(val ok: Boolean, val text: String?, val error: String?)
