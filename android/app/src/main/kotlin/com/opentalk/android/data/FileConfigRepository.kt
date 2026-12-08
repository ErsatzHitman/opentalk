package com.opentalk.android.data

import com.opentalk.android.api.ConfigRepository
import com.opentalk.android.api.TextCore
import com.opentalk.android.model.OtConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** `filesDir/config.json`, atomic write (Package 5). The P0 stub keeps the config in memory only. */
@Suppress("unused") // P0 stub: the collaborators are used by Package 5
class FileConfigRepository(private val filesDir: File, private val core: TextCore) : ConfigRepository {
    private val flow = MutableStateFlow(OtConfig())

    override val config: StateFlow<OtConfig> = flow
    override fun snapshot(): OtConfig = flow.value
    override suspend fun update(transform: (OtConfig) -> OtConfig) {
        flow.value = transform(flow.value)
    }
}
