package com.opentalk.android.service

import android.app.Activity
import android.os.Bundle

/** Non-focusable 1x1 window whose only job is to promote the foreground service (Package 6). */
class MicBootstrapActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
    }
}
