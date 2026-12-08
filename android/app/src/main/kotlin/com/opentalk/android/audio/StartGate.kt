package com.opentalk.android.audio

/** Pure port of `dictation.rs` `start_with_timeout` (Package 4). */
@Suppress("unused") // P0 stub
class StartGate<T : Any>(
    private val timeoutMs: Long,
    private val starter: () -> T,
    private val discard: (T) -> Unit,
)
