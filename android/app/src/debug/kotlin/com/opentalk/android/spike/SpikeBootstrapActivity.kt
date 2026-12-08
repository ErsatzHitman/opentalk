package com.opentalk.android.spike

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager

/**
 * S1e. `focusable = false`: the 1x1 / alpha 0 / NOT_FOCUSABLE | NOT_TOUCHABLE window the real MicBootstrapActivity
 * will use. `focusable = true`: a normal translucent activity for comparison. Both promote the spike service and
 * finish within one frame; SpikeService compares the focused field of the other app before and after.
 */
class SpikeBootstrapActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val focusable = intent.getBooleanExtra(EXTRA_FOCUSABLE, false)
        if (!focusable) {
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            window.setLayout(1, 1)
            window.attributes = window.attributes.apply { alpha = 0f }
        }
        SpikeLog.log("bootstrap activity created (focusable=$focusable)")
        startForegroundService(Intent(this, SpikeService::class.java).setAction(SpikeService.ACTION_PROMOTE_FROM_BOOTSTRAP))
        finish()
    }

    companion object {
        const val EXTRA_FOCUSABLE = "focusable"
    }
}
