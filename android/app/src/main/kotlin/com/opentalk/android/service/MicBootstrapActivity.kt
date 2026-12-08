package com.opentalk.android.service

import android.app.Activity
import android.os.Bundle
import android.view.WindowManager
import com.opentalk.android.util.Intents

/**
 * R2 of the promotion ladder (PLAN 12.3): a visible activity window whose only job is to let [BubbleService] call
 * `startForeground` with the microphone type from an eligible context. Its window is non-focusable and non-touchable,
 * 1x1 px and fully transparent, so the text field the user is dictating into keeps its focus and its IME. It promotes
 * and finishes within one frame.
 */
class MicBootstrapActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        window.setLayout(1, 1)
        val lp = window.attributes
        lp.alpha = 0f
        lp.width = 1
        lp.height = 1
        window.attributes = lp
        promote()
    }

    override fun onResume() {
        super.onResume()
        // the window is certainly visible now: promote again if the first attempt (during onCreate) did not take
        if (BubbleService.current?.promotedNow != true) promote()
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun promote() {
        // direct call while this window is the resumed one; the intent covers a service that is not running
        val service = BubbleService.current
        if (service != null) service.promoteMic() else Intents.promoteMic(this)
    }
}
