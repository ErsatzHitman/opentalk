package com.opentalk.android.spike

import android.os.Handler
import android.os.Looper
import com.opentalk.android.util.OtLog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** In-memory ring buffer + logcat (tag `Spike`) for the spike harness. Never logs text, only lengths and flags. */
object SpikeLog {
    private const val TAG = "Spike"
    private val buffer = ArrayDeque<String>()
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    var listener: ((String) -> Unit)? = null

    fun log(msg: String) {
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(Date())
        val line = "$stamp $msg"
        synchronized(buffer) {
            buffer.addLast(line)
            while (buffer.size > 400) buffer.removeFirst()
        }
        OtLog.i(TAG, msg)
        main.post { listener?.invoke(line) }
    }

    fun snapshot(): List<String> = synchronized(buffer) { buffer.toList() }

    fun clear() {
        synchronized(buffer) { buffer.clear() }
    }
}
