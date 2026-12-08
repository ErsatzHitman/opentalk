package com.opentalk.android.bubble

import android.view.Choreographer

/** A [FrameSource] the test drives by hand: nothing runs until [runFrame]. */
class ManualFrames : FrameSource {
    var pending: Choreographer.FrameCallback? = null
        private set
    var posted = 0
        private set

    override fun post(callback: Choreographer.FrameCallback) {
        pending = callback
        posted++
    }

    override fun remove(callback: Choreographer.FrameCallback) {
        if (pending === callback) pending = null
    }

    /** Runs the pending frame, if any. Returns whether one ran. */
    fun runFrame(): Boolean {
        val cb = pending ?: return false
        pending = null
        cb.doFrame(0L)
        return true
    }
}
