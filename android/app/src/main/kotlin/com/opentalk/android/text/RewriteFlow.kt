package com.opentalk.android.text

import com.opentalk.android.api.LlmClient
import com.opentalk.android.api.TextCore
import com.opentalk.android.model.Clock
import com.opentalk.android.model.LlmTask
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.RewriteDetection
import com.opentalk.android.model.RewriteState
import com.opentalk.android.util.OtLog

/**
 * Rewrite branch of the text pipeline (PLAN 11.4, `MATCH` and `ONLY_PHRASE`; desktop `pipeline.rs:184-218`). The rewrite
 * replaces the cleanup call, so it works with AI cleanup off; a failed rewrite does NOT fall back to cleanup (that could
 * add seconds after a long wait): the deterministic body is used.
 */
object RewriteFlow {
    /** A body shorter than this many words without instructions is pasted as spoken, no call. */
    const val MIN_WORDS = 4

    /** Text to continue with (before snippets), the state, the body before the rewrite (Done only) and the call time. */
    data class Result(val text: String, val state: RewriteState, val original: String?, val ms: Long)

    /** `ONLY_PHRASE`: the speaker said the trigger and nothing else. */
    val nothingToRewrite = Result(text = "", state = RewriteState.NothingToRewrite, original = null, ms = 0)

    /** [detection] must be a `MATCH`. [lang] is the resolved prompt language. */
    internal suspend fun run(
        core: TextCore,
        llm: LlmClient,
        cfg: OtConfig,
        lang: String?,
        detection: RewriteDetection,
        clock: Clock,
    ): Result {
        val body = detection.body
        val instructions = detection.instructions?.trim()?.takeIf { it.isNotEmpty() }
        if (instructions == null && core.rewriteWordCount(body) < MIN_WORDS) {
            return Result(body, RewriteState.Skipped, null, 0)
        }
        val task = if (instructions != null) LlmTask.GUIDED_REWRITE else LlmTask.REWRITE
        // Dictionary words AND snippet triggers: the model must keep a trigger intact, the snippet is expanded afterwards.
        val hints = core.hintWords(cfg.dictionary, cfg.snippets)
        val system = core.rewriteSystemPrompt(lang, hints, instructions)
        val user = core.userMessage(task, body)
        val t0 = clock.nowMs()
        val outcome = LlmStep.ask(core, llm, task, cfg, system, user, body, emptyMessage = "empty rewrite")
        val ms = clock.nowMs() - t0
        return when (outcome) {
            is LlmStep.Outcome.Ok -> {
                OtLog.i(TAG, "rewrite answered in $ms ms")
                Result(outcome.text, RewriteState.Done, body, ms)
            }
            is LlmStep.Outcome.Failed -> {
                OtLog.w(TAG, "rewrite failed after $ms ms (${outcome.error.javaClass.simpleName}); using the text as dictated")
                Result(body, RewriteState.Failed(outcome.error), null, ms)
            }
        }
    }

    private const val TAG = "RewriteFlow"
}
