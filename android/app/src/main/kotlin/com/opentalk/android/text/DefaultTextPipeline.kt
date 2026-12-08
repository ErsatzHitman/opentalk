package com.opentalk.android.text

import com.opentalk.android.api.LlmClient
import com.opentalk.android.api.TextCore
import com.opentalk.android.api.TextPipeline
import com.opentalk.android.model.CleanedText
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.RewriteState

/** Port of `pipeline.rs:136-225` (Package 3). The P0 stub passes the raw text through. */
@Suppress("unused") // P0 stub: the collaborators are used by Package 3
class DefaultTextPipeline(
    private val core: TextCore,
    private val llm: LlmClient,
) : TextPipeline {
    override suspend fun clean(raw: String, detectedLang: String?, speechMs: Long, cfg: OtConfig): CleanedText =
        CleanedText(
            raw = raw, text = raw, aiCleaned = false, cleanupError = null, cleanupMs = 0,
            rewrite = RewriteState.None, rewriteMs = 0, original = null,
        )
}
