package com.opentalk.android.util

/** level = android.util.Log priority numbers (3 debug .. 6 error), but no import. */
fun interface LogSink {
    fun log(level: Int, tag: String, msg: String, t: Throwable?)
}

/**
 * The only logging entry point (PLAN 4.10): pure classes never touch android.util.Log. Never pass dictated text,
 * API keys or accessibility node text to any of these calls.
 */
object OtLog {
    /** Tests install a collecting sink; `OpenTalkApp` installs [LogcatSink]. */
    @Volatile
    var sink: LogSink = LogSink { _, _, _, _ -> }

    fun d(tag: String, msg: String) = sink.log(3, tag, msg, null)
    fun i(tag: String, msg: String) = sink.log(4, tag, msg, null)
    fun w(tag: String, msg: String, t: Throwable? = null) = sink.log(5, tag, msg, t)
    fun e(tag: String, msg: String, t: Throwable? = null) = sink.log(6, tag, msg, t)
}
