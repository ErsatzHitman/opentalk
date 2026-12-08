package com.opentalk.android

import android.app.Application
import com.opentalk.android.core.RustTextCore
import com.opentalk.android.data.RetentionPruner
import com.opentalk.android.util.LogcatSink
import com.opentalk.android.util.OtLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Application: installs the logcat sink, loads the native core (a failure is tolerated: the app, STT and insertion
 * keep working and every `TextCore` call throws `CoreException`, which the pipeline degrades to raw text), then
 * builds the [AppGraph]. Reachable as `(context.applicationContext as OpenTalkApp).graph`.
 */
class OpenTalkApp : Application() {
    lateinit var graph: AppGraph
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
        // History retention is enforced for the life of the process (startup, every few hours, and on a setting change).
        appScope.launch { RetentionPruner(this, graph.config, graph.history).start() }
        // Android drops notification bubbles on reboot or an app update: show the Android bubble again if it is on.
        try {
            graph.systemBubble.repostIfOn()
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "android bubble not shown", e)
        }
    }

    private companion object {
        const val TAG = "OpenTalkApp"
    }
}
