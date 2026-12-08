package com.opentalk.android.audio

import android.content.Context
import com.opentalk.android.api.MediaFocus

/** `AUDIOFOCUS_GAIN_TRANSIENT` while recording (Package 4). */
@Suppress("unused") // P0 stub: the context is used by Package 4
class AudioFocusMediaFocus(private val context: Context) : MediaFocus {
    override fun acquire(): Boolean = true
    override fun release() {}
}
