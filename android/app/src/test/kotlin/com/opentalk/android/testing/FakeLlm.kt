package com.opentalk.android.testing

import com.opentalk.android.api.LlmClient
import com.opentalk.android.api.TextPipeline
import com.opentalk.android.model.CleanedText
import com.opentalk.android.model.LlmException
import com.opentalk.android.model.LlmTask
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.RewriteState

/** Scriptable [LlmClient]: `reply` per call or `failure`. Records (task, system, user). */
class FakeLlmClient : LlmClient {
    var reply: (LlmTask, String, String) -> String = { _, _, user -> user }
    var failure: LlmException? = null
    val calls = mutableListOf<Triple<LlmTask, String, String>>()
    var prewarmCount = 0
        private set

    override suspend fun complete(task: LlmTask, cfg: OtConfig, system: String, user: String): String {
        calls += Triple(task, system, user)
        failure?.let { throw it }
        return reply(task, system, user)
    }

    override fun prewarm(cfg: OtConfig) { prewarmCount++ }
}

/** [TextPipeline] returning the raw text unchanged unless `result` is set. */
class FakeTextPipeline : TextPipeline {
    var result: ((String) -> CleanedText)? = null

    override suspend fun clean(raw: String, detectedLang: String?, speechMs: Long, cfg: OtConfig): CleanedText =
        result?.invoke(raw) ?: CleanedText(raw, raw, false, null, 0, RewriteState.None, 0, null)
}
