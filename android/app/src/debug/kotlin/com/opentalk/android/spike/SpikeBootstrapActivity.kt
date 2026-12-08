package com.opentalk.android.spike

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager

/**
 * S1e. A line-for-line copy of the production `MicBootstrapActivity` flow, so the verdict holds for the real one:
 * `focusable = false` is the 1x1 / alpha 0 / NOT_FOCUSABLE | NOT_TOUCHABLE window; `focusable = true` is a normal
 * translucent activity for comparison. Like the real one it promotes the spike service with a direct call in
 * `onCreate` and again in `onResume` when the first attempt did not take, and it finishes only in `onResume`, so its
 * window really is resumed and visible while the focus snapshots are taken (a window that is finished in `onCreate`
 * never shows and cannot lose anybody's focus or IME).
 */
class SpikeBootstrapActivity : Activity() {
    private var focusable = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        focusable = intent.getBooleanExtra(EXTRA_FOCUSABLE, false)
        if (!focusable) {
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            window.setLayout(1, 1)
            val lp = window.attributes
            lp.alpha = 0f
            lp.width = 1
            lp.height = 1
            window.attributes = lp
        }
        SpikeLog.log("bootstrap activity created (focusable=$focusable)")
        promote("onCreate")
    }

    override fun onResume() {
        super.onResume()
        SpikeLog.log("bootstrap activity resumed (focusable=$focusable): ${SpikeProbe.focusSnapshot()}")
        if (!promoted) promote("onResume")
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private var promoted = false

    private fun promote(from: String) {
        val service = SpikeService.current
        if (service != null) {
            service.promoteFromBootstrap()
            promoted = true
        } else {
            SpikeLog.log("bootstrap[$from]: spike service not running, starting it with a promote intent")
            startForegroundService(Intent(this, SpikeService::class.java).setAction(SpikeService.ACTION_PROMOTE_FROM_BOOTSTRAP))
        }
    }

    companion object {
        const val EXTRA_FOCUSABLE = "focusable"
    }
}
