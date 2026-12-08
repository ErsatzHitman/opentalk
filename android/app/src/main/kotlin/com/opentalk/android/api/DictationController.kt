package com.opentalk.android.api

import com.opentalk.android.model.DictationUiState
import com.opentalk.android.model.Input
import com.opentalk.android.model.LevelSource
import com.opentalk.android.model.RetryInfo
import kotlinx.coroutines.flow.StateFlow

interface DictationController {
    val state: StateFlow<DictationUiState>
    val level: LevelSource

    /** Non-null while the RetrySlot holds audio (after an STT failure, or after a silent/empty discard when keepFailedAudio && saveDiscarded). */
    val retryInfo: StateFlow<RetryInfo?>
    fun dispatch(input: Input)
    fun retryLast()

    /** True and starts a retry only when retryInfo.entryId == entryId and the machine is IDLE. */
    fun retryEntry(entryId: Long): Boolean
    fun dismissToast(id: Long)

    /** Cancels everything, releases mic/focus (service onDestroy). */
    fun shutdown()
}
