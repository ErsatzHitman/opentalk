package com.opentalk.android.api

import com.opentalk.android.model.OtConfig
import kotlinx.coroutines.flow.StateFlow

interface ConfigRepository {
    val config: StateFlow<OtConfig>
    fun snapshot(): OtConfig

    /** Atomic write config.json.tmp -> rename; emits the new value. */
    suspend fun update(transform: (OtConfig) -> OtConfig)
}
