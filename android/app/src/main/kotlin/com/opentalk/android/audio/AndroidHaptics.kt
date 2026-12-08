package com.opentalk.android.audio

import android.content.Context
import com.opentalk.android.api.ConfigRepository
import com.opentalk.android.api.Haptics

/** Predefined vibration effects gated by `bubble.haptics` (Package 4). */
@Suppress("unused") // P0 stub: the collaborators are used by Package 4
class AndroidHaptics(private val context: Context, private val config: ConfigRepository) : Haptics {
    override fun start() {}
    override fun stop() {}
    override fun cancel() {}
    override fun error() {}
}
