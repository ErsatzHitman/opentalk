package com.opentalk.android.text

import com.opentalk.android.api.CoreException
import com.opentalk.android.api.LlmClient
import com.opentalk.android.api.TextCore
import com.opentalk.android.api.TextPipeline
import com.opentalk.android.model.CleanedText
import com.opentalk.android.model.Clock
import com.opentalk.android.model.LlmError
import com.opentalk.android.model.LlmTask
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.RewriteDetection
import com.opentalk.android.model.RewriteState
import com.opentalk.android.model.SystemClock
import com.opentalk.android.model.rewriteTriggerEffective
import com.opentalk.android.util.OtLog

/**
 * Port of desktop `pipeline.rs:136-225` (PLAN 11.4): deterministic cleanup in Rust, then either an AI cleanup, or a voice
 * rewrite, then snippets. Every prompt, validation and detection rule lives in Rust ([TextCore]); this class only
 * sequences them. A [CoreException] from the bridge degrades to the raw text, never crashes a dictation.
 */
class DefaultTextPipeline(
    private val core: TextCore,
    private val llm: LlmClient,
    private val clock: Clock = SystemClock,
) : TextPipeline {
    override suspend fun clean(raw: String, detectedLang: String?, speechMs: Long, cfg: OtConfig): CleanedText {
        val t0 = clock.nowMs()
        if (!core.available) return degraded(raw, t0)
        return try {
            run(raw, detectedLang, speechMs, cfg, t0)
        } catch (e: CoreException) {
            OtLog.w(TAG, "text core failed (${e.javaClass.simpleName}); using the raw transcript")
            degraded(raw, t0)
        }
    }

    private suspend fun run(raw: String, detectedLang: String?, speechMs: Long, cfg: OtConfig, t0: Long): CleanedText {
        val lang = if (cfg.language.trim().equals("auto", ignoreCase = true)) detectedLang else cfg.language
        // Desktop (llm/mod.rs:95,149) always hands the prompt builders the CONFIGURED language, never the detected one:
        // with "auto" the model gets the auto-detect instruction. The detected language only feeds the deterministic
        // cleanup context and the rewrite-trigger detection (pipeline.rs `detect_trigger(ctx)`).
        val promptLang = cfg.language
        val det = core.cleanup(raw, cfg, detectedLang, speechMs)

        // Voice rewrite is detected on the deterministic text, before any LLM and before snippets. Filler-only or
        // hallucination text is empty here: it never reaches detection or a model (pipeline.rs:156).
        val detection =
            if (det.isEmpty() || cfg.rewriteTriggerEffective() == null) {
                NO_MATCH
            } else {
                core.detectRewrite(det, cfg, lang).also {
                    if (it.phraseProblem != null) OtLog.w(TAG, "the rewrite phrase is not usable; voice rewrite is off")
                }
            }

        var text = det
        var aiCleaned = false
        var cleanupError: LlmError? = null
        var state: RewriteState = RewriteState.None
        var original: String? = null
        var rewriteMs = 0L

        when (detection.kind) {
            RewriteDetection.Kind.NO_MATCH -> if (det.isNotBlank() && cfg.aiCleanup.enabled) {
                val t = clock.nowMs()
                val system = core.cleanupSystemPrompt(cfg.aiCleanup.customPrompt, promptLang, cfg.dictionary)
                val user = core.userMessage(LlmTask.CLEANUP, det)
                val outcome = LlmStep.ask(core, llm, LlmTask.CLEANUP, cfg, system, user, det, emptyMessage = "the model returned nothing")
                val ms = clock.nowMs() - t
                // Never fatal: without a usable answer the deterministic text is pasted.
                when (outcome) {
                    is LlmStep.Outcome.Ok -> {
                        OtLog.i(TAG, "ai cleanup answered in $ms ms")
                        text = outcome.text
                        aiCleaned = true
                    }
                    is LlmStep.Outcome.Failed -> {
                        OtLog.w(TAG, "ai cleanup failed after $ms ms (${outcome.error.javaClass.simpleName}); keeping the transcript")
                        cleanupError = outcome.error
                    }
                }
            }
            RewriteDetection.Kind.ONLY_PHRASE -> {
                OtLog.i(TAG, "rewrite phrase with nothing to rewrite")
                val r = RewriteFlow.nothingToRewrite
                text = r.text
                state = r.state
            }
            RewriteDetection.Kind.MATCH -> {
                val r = RewriteFlow.run(core, llm, cfg, promptLang, detection, clock)
                text = r.text
                state = r.state
                original = r.original
                rewriteMs = r.ms
            }
        }

        if (text.isNotEmpty()) text = core.expandSnippets(text, cfg.snippets)
        return CleanedText(
            raw = raw,
            text = text,
            aiCleaned = aiCleaned,
            cleanupError = cleanupError,
            cleanupMs = clock.nowMs() - t0,
            rewrite = state,
            rewriteMs = rewriteMs,
            original = original,
        )
    }

    private fun degraded(raw: String, t0: Long) = CleanedText(
        raw = raw, text = raw, aiCleaned = false, cleanupError = null, cleanupMs = clock.nowMs() - t0,
        rewrite = RewriteState.None, rewriteMs = 0, original = null,
    )

    private companion object {
        const val TAG = "TextPipeline"
        val NO_MATCH = RewriteDetection(RewriteDetection.Kind.NO_MATCH, "", null, null)
    }
}
