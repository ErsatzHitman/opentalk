package com.opentalk.android.audio

import android.content.Context
import com.opentalk.android.api.CuePlayer

/** Start / stop cues over `AudioTrack` (Package 4). */
@Suppress("unused") // P0 stub: the context is used by Package 4
class AndroidCuePlayer(private val context: Context) : CuePlayer {
    override val startDurationMs: Long = 220
    override fun playStart() {}
    override fun playStop() {}
    override fun release() {}
}
