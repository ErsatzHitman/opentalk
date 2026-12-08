package com.opentalk.android.engine

import com.opentalk.android.api.AudioCapture
import com.opentalk.android.api.ClipboardWriter
import com.opentalk.android.api.ConfigRepository
import com.opentalk.android.api.CuePlayer
import com.opentalk.android.api.DictationController
import com.opentalk.android.api.Haptics
import com.opentalk.android.api.HistoryStore
import com.opentalk.android.api.LlmClient
import com.opentalk.android.api.MediaFocus
import com.opentalk.android.api.MicForeground
import com.opentalk.android.api.OnDeviceStt
import com.opentalk.android.api.SecretStore
import com.opentalk.android.api.SttService
import com.opentalk.android.api.TargetTracker
import com.opentalk.android.api.TextInserter
import com.opentalk.android.api.TextPipeline
import com.opentalk.android.api.VadAnalyzer
import com.opentalk.android.model.Clock
import com.opentalk.android.model.DictationUiState
import com.opentalk.android.model.Input
import com.opentalk.android.model.LevelSource
import com.opentalk.android.model.RetryInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The dictation controller (Package 5). The P0 stub is inert: it holds an idle state and ignores every input. */
@Suppress("unused") // P0 stub: the collaborators are used by Package 5
class DefaultDictationController(
    private val scope: CoroutineScope,
    private val config: ConfigRepository,
    private val secrets: SecretStore,
    private val history: HistoryStore,
    private val stt: SttService,
    private val llm: LlmClient,
    private val text: TextPipeline,
    private val capture: AudioCapture,
    private val vad: VadAnalyzer,
    private val cues: CuePlayer,
    private val haptics: Haptics,
    private val mediaFocus: MediaFocus,
    private val onDevice: OnDeviceStt,
    private val targets: TargetTracker,
    private val inserter: TextInserter,
    private val clipboard: ClipboardWriter,
    private val micForeground: MicForeground,
    private val clock: Clock,
) : DictationController {
    private val uiState = MutableStateFlow(DictationUiState())
    private val retry = MutableStateFlow<RetryInfo?>(null)

    override val state: StateFlow<DictationUiState> = uiState
    override val level: LevelSource = LevelSource { 0f }
    override val retryInfo: StateFlow<RetryInfo?> = retry

    override fun dispatch(input: Input) {}
    override fun retryLast() {}
    override fun retryEntry(entryId: Long): Boolean = false
    override fun dismissToast(id: Long) {}
    override fun shutdown() {}
}
