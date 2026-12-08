package com.opentalk.android.testing

import com.opentalk.android.api.ConfigRepository
import com.opentalk.android.model.OtConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** In-memory [ConfigRepository]; `updates` counts the writes so tests can assert "every setting writes through". */
class FakeConfigRepository(initial: OtConfig = OtConfig()) : ConfigRepository {
    private val flow = MutableStateFlow(initial)

    var updates = 0
        private set

    override val config: StateFlow<OtConfig> = flow

    override fun snapshot(): OtConfig = flow.value

    override suspend fun update(transform: (OtConfig) -> OtConfig) {
        flow.value = transform(flow.value)
        updates++
    }
}
