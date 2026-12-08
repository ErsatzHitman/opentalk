package com.opentalk.android.testing

import android.content.Context
import com.opentalk.android.api.DictationController
import com.opentalk.android.api.MicDevice
import com.opentalk.android.api.MicDeviceLister
import com.opentalk.android.api.MicForeground
import com.opentalk.android.api.OverlayHostProvider
import com.opentalk.android.model.DictationUiState
import com.opentalk.android.model.Input
import com.opentalk.android.model.LevelSource
import com.opentalk.android.model.MicEnsureResult
import com.opentalk.android.model.RetryInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class FakeMicForeground(var result: MicEnsureResult = MicEnsureResult.READY) : MicForeground {
    var ensureCount = 0
        private set
    var invalidated = 0
        private set

    override suspend fun ensure(): MicEnsureResult { ensureCount++; return result }
    override fun invalidate() { invalidated++ }
    override fun release() {}
}

class FakeOverlayHostProvider(connected: Boolean = false, private val context: Context? = null) : OverlayHostProvider {
    private val flow = MutableStateFlow(connected)
    override val connected: StateFlow<Boolean> = flow
    override fun accessibilityContext(): Context? = if (flow.value) context else null

    fun setConnected(value: Boolean) { flow.value = value }
}

class FakeMicDeviceLister(var devices: List<MicDevice> = emptyList()) : MicDeviceLister {
    override fun list(): List<MicDevice> = devices
}

/** [DictationController] whose state is set by the test; records dispatched inputs. */
class FakeDictationController : DictationController {
    val uiState = MutableStateFlow(DictationUiState())
    val retry = MutableStateFlow<RetryInfo?>(null)
    val inputs = mutableListOf<Input>()
    val dismissed = mutableListOf<Long>()
    var retried = 0
        private set
    var retriedEntries = mutableListOf<Long>()
    var shutdownCalled = false
        private set
    var levelValue = 0f

    override val state: StateFlow<DictationUiState> = uiState
    override val level: LevelSource = LevelSource { levelValue }
    override val retryInfo: StateFlow<RetryInfo?> = retry
    override fun dispatch(input: Input) { inputs += input }
    override fun retryLast() { retried++ }
    override fun retryEntry(entryId: Long): Boolean {
        retriedEntries += entryId
        return retry.value?.entryId == entryId
    }

    override fun dismissToast(id: Long) { dismissed += id }
    override fun shutdown() { shutdownCalled = true }
}
