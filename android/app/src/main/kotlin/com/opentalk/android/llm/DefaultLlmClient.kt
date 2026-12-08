package com.opentalk.android.llm

import com.opentalk.android.api.HttpTransport
import com.opentalk.android.api.LlmClient
import com.opentalk.android.api.SecretStore
import com.opentalk.android.model.LlmError
import com.opentalk.android.model.LlmException
import com.opentalk.android.model.LlmTask
import com.opentalk.android.model.OtConfig

/** Port of desktop `llm/mod.rs` (Package 3). */
@Suppress("unused") // P0 stub: the collaborators are used by Package 3
class DefaultLlmClient(
    private val http: HttpTransport,
    private val secrets: SecretStore,
) : LlmClient {
    override suspend fun complete(task: LlmTask, cfg: OtConfig, system: String, user: String): String =
        throw LlmException(LlmError.NotConfigured)
}
