package com.opentalk.android.testing

import com.opentalk.android.util.LogSink
import com.opentalk.android.util.OtLog
import java.util.concurrent.CopyOnWriteArrayList

/** Collecting [LogSink]. `FakeLog.install()` in `@Before`, `FakeLog.uninstall()` in `@After`. */
class FakeLog : LogSink {
    data class Entry(val level: Int, val tag: String, val msg: String, val t: Throwable?)

    val entries = CopyOnWriteArrayList<Entry>()
    private var previous: LogSink? = null

    override fun log(level: Int, tag: String, msg: String, t: Throwable?) {
        entries += Entry(level, tag, msg, t)
    }

    fun messages(level: Int? = null): List<String> = entries.filter { level == null || it.level == level }.map { it.msg }

    fun install(): FakeLog {
        previous = OtLog.sink
        OtLog.sink = this
        return this
    }

    fun uninstall() {
        previous?.let { OtLog.sink = it }
        previous = null
    }
}
