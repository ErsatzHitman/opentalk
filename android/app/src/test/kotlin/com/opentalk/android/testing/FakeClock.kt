package com.opentalk.android.testing

import com.opentalk.android.model.Clock

/** Manually advanced [Clock]. */
class FakeClock(private var now: Long = 1_700_000_000_000L) : Clock {
    override fun nowMs(): Long = now

    fun advance(ms: Long) {
        now += ms
    }

    fun set(ms: Long) {
        now = ms
    }
}
