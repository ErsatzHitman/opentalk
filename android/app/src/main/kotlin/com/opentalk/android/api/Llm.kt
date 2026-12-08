package com.opentalk.android.api

import com.opentalk.android.model.CleanedText
import com.opentalk.android.model.LlmTask
import com.opentalk.android.model.OtConfig

interface LlmClient {
    /** Throws [com.opentalk.android.model.LlmException]. */
    suspend fun complete(task: LlmTask, cfg: OtConfig, system: String, user: String): String

    /** Default no-op. */
    fun prewarm(cfg: OtConfig) {}
}

interface TextPipeline {
    suspend fun clean(raw: String, detectedLang: String?, speechMs: Long, cfg: OtConfig): CleanedText
}
