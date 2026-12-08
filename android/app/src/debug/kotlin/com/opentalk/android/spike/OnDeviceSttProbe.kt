package com.opentalk.android.spike

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.SttException
import com.opentalk.android.ondevice.AndroidOnDeviceStt
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Debug-only: runs the real on-device engine ([AndroidOnDeviceStt.transcribe], the FED path) on a 16 kHz mono WAV in
 * the app's files directory, with no microphone involved. Logs only word counts and whether an expected word came
 * back, never the text.
 *
 *     adb shell am broadcast -n com.opentalk.android/.spike.OnDeviceSttProbe --es wav probe.wav --ei runs 5 --es expect waiting
 */
class OnDeviceSttProbe : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val name = intent.getStringExtra("wav") ?: "probe.wav"
        val runs = intent.getIntExtra("runs", 3)
        val expect = intent.getStringExtra("expect").orEmpty()
        val pending = goAsync()
        val app = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val pcm = readWav(File(app.filesDir, name))
                val stt = AndroidOnDeviceStt(app)
                SpikeLog.log("probe: mode=${stt.mode} samples=${pcm.size}")
                repeat(runs) { i ->
                    try {
                        val text = stt.transcribe(PcmAudio(pcm), "en", emptyList()).text
                        val words = text.split(' ', '\n', '\t').count { it.isNotBlank() }
                        val hit = expect.isNotEmpty() && text.contains(expect, ignoreCase = true)
                        SpikeLog.log("probe run ${i + 1}: words=$words expected=$hit")
                    } catch (e: SttException) {
                        SpikeLog.log("probe run ${i + 1}: failed ${e.code}")
                    }
                }
            } catch (e: Exception) {
                SpikeLog.log("probe: ${e.javaClass.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }

    private fun readWav(file: File): ShortArray {
        val bytes = file.readBytes()
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(bytes, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (id == "data") {
                val data = ByteBuffer.wrap(bytes, pos + 8, minOf(size, bytes.size - pos - 8)).order(ByteOrder.LITTLE_ENDIAN)
                return ShortArray(data.remaining() / 2) { data.short }
            }
            pos += 8 + size + (size and 1)
        }
        error("no data chunk")
    }
}
