package com.opentalk.android.util

import android.util.Log

/** The ONLY file that may import android.util.Log (enforced by the `checkNoRawLog` Gradle task). */
object LogcatSink : LogSink {
    override fun log(level: Int, tag: String, msg: String, t: Throwable?) {
        val fullTag = if (tag.length <= 23) tag else tag.substring(0, 23)
        if (t == null) {
            Log.println(level, fullTag, msg)
        } else {
            Log.println(level, fullTag, msg + "\n" + Log.getStackTraceString(t))
        }
    }
}
