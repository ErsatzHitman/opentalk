package com.opentalk.android

import android.app.Application
import com.opentalk.android.core.RustTextCore
import com.opentalk.android.util.LogcatSink
import com.opentalk.android.util.OtLog

/**
 * Application: installs the logcat sink, loads the native core (a failure is tolerated: the app, STT and insertion
 * keep working and every `TextCore` call throws `CoreException`, which the pipeline degrades to raw text), then
 * builds the [AppGraph]. Reachable as `(context.applicationContext as OpenTalkApp).graph`.
 */
class OpenTalkApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        OtLog.sink = LogcatSink
        try {
            val reply: String? = OpenTalkNative.init(filesDir.path)
            if (reply == null || !reply.contains("\"ok\":true")) {
                OtLog.e(TAG, "native core init was refused")
            }
        } catch (e: LinkageError) {
            // UnsatisfiedLinkError, ExceptionInInitializerError (static init of OpenTalkCore) or NoClassDefFoundError.
            RustTextCore.markUnavailable()
            OtLog.e(TAG, "native core unavailable", e)
        }
        graph = AppGraph(this)
    }

    private companion object {
        const val TAG = "OpenTalkApp"
    }
}
