package com.opentalk.android.text

import com.opentalk.android.api.LlmClient
import com.opentalk.android.api.TextCore
import com.opentalk.android.model.LlmError
import com.opentalk.android.model.LlmException
import com.opentalk.android.model.LlmTask
import com.opentalk.android.model.OtConfig
import com.opentalk.android.api.CoreException
import kotlinx.coroutines.CancellationException

/** One LLM call followed by `TextCore.validate`: the shared core of the cleanup and the rewrite branches. */
internal object LlmStep {
    sealed interface Outcome {
        /** Validated, sanitized and trimmed; never blank. */
        data class Ok(val text: String) : Outcome
        data class Failed(val error: LlmError) : Outcome
    }

    /**
     * Asks the model and validates the answer against [input]. An [LlmException], an invalid answer (`validate` says no)
     * and an empty answer all end in [Outcome.Failed] (the caller keeps its deterministic text). A `CoreException` from
     * the bridge is NOT caught here: the pipeline degrades to the raw text. Cancellation propagates.
     */
    suspend fun ask(
        core: TextCore,
        llm: LlmClient,
        task: LlmTask,
        cfg: OtConfig,
        system: String,
        user: String,
        input: String,
        emptyMessage: String,
    ): Outcome {
        val reply = try {
            llm.complete(task, cfg, system, user)
        } catch (e: LlmException) {
            return Outcome.Failed(e.error)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CoreException) {
            throw e
        } catch (e: Exception) {
            // A client that breaks its contract must not take the dictation down; the class name carries no dictated text.
            return Outcome.Failed(LlmError.Network("unexpected ${e.javaClass.simpleName}"))
        }
        if (reply.isBlank()) return Outcome.Failed(LlmError.InvalidOutput(emptyMessage))
        val verdict = core.validate(task, input, reply)
        if (!verdict.ok) return Outcome.Failed(LlmError.InvalidOutput(verdict.error ?: "output rejected"))
        val text = verdict.text?.trim().orEmpty()
        return if (text.isEmpty()) Outcome.Failed(LlmError.InvalidOutput(emptyMessage)) else Outcome.Ok(text)
    }
}
