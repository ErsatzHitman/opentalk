package com.opentalk.android.spike

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.opentalk.android.access.AccessibilityBridge
import kotlin.math.abs

/** The measurements of the S1 / S2 spikes. Everything blocking must run off the main thread. */
object SpikeProbe {
    /** Fixed string written by the SET_TEXT test (S2). It is a constant, not dictated text. */
    const val SET_TEXT_SAMPLE = "OpenTalk spike"

    fun hasMic(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /**
     * S1a: records 2 s with `AudioRecord` (VOICE_RECOGNITION, 16 kHz) and reports whether the OS zero-filled it.
     * A promotion that did not throw can still be silenced, so this is the real test.
     */
    @SuppressLint("MissingPermission") // guarded by hasMic() right below
    fun recordProbe(ctx: Context, label: String) {
        if (!hasMic(ctx)) {
            SpikeLog.log("probe[$label]: RECORD_AUDIO not granted")
            return
        }
        val rate = 16_000
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate / 5 * 2),
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            SpikeLog.log("probe[$label]: AudioRecord not initialised")
            rec.release()
            return
        }
        try {
            rec.startRecording()
            val buf = ShortArray(1_600)
            var total = 0
            var peak = 0
            var nonZero = 0
            val end = SystemClock.elapsedRealtime() + 2_000
            while (SystemClock.elapsedRealtime() < end) {
                val n = rec.read(buf, 0, buf.size)
                if (n < 0) {
                    SpikeLog.log("probe[$label]: read error $n")
                    break
                }
                for (i in 0 until n) {
                    val a = abs(buf[i].toInt())
                    if (a > peak) peak = a
                    if (a != 0) nonZero++
                }
                total += n
            }
            val silenced = clientSilenced(ctx, rec.audioSessionId)
            SpikeLog.log("probe[$label]: samples=$total peak=$peak nonZero=$nonZero allZero=${nonZero == 0} isClientSilenced=$silenced")
        } catch (e: RuntimeException) {
            SpikeLog.log("probe[$label]: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try { rec.stop() } catch (_: IllegalStateException) { }
            rec.release()
        }
    }

    private fun clientSilenced(ctx: Context, sessionId: Int): Boolean? {
        val am = ctx.getSystemService(AudioManager::class.java)
        return am.activeRecordingConfigurations.firstOrNull { it.clientAudioSessionId == sessionId }?.isClientSilenced
    }

    /** One line about the focused input node and whether an IME window exists (S1e). */
    fun focusSnapshot(): String {
        val svc = AccessibilityBridge.service() ?: return "accessibility service not connected"
        val node = svc.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val ime = svc.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val focus = if (node == null) "none" else "${node.packageName}/${node.className} editable=${node.isEditable}"
        return "inputFocus=$focus imeWindow=$ime"
    }

    /**
     * S2: dumps the focused input node of the foreground app (class name, editable, password, text LENGTH only,
     * supported actions) and performs ACTION_SET_TEXT with [SET_TEXT_SAMPLE]; reports whether the node text changed
     * within 250 ms and within 1500 ms (async apply in Chrome / Flutter / React Native).
     */
    fun dumpFocusAndSetText(label: String) {
        val svc = AccessibilityBridge.service()
        if (svc == null) {
            SpikeLog.log("dump[$label]: accessibility service is not connected")
            return
        }
        val root = svc.rootInActiveWindow
        if (root == null) {
            SpikeLog.log("dump[$label]: no active window root")
            return
        }
        val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (node == null) {
            SpikeLog.log("dump[$label]: findFocus(FOCUS_INPUT) = null (root ${root.packageName}/${root.className})")
            return
        }
        val actions = node.actionList.joinToString(",") { "${it.id}:${it.label ?: ""}" }
        SpikeLog.log(
            "dump[$label]: pkg=${node.packageName} class=${node.className} editable=${node.isEditable} " +
                "password=${node.isPassword} hintShown=${node.isShowingHintText} textLen=${node.text?.length ?: -1} actions=[$actions]",
        )
        val before = node.text?.toString()
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, SET_TEXT_SAMPLE) }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        var changedAt: Long = -1
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start <= 1_500) {
            node.refresh()
            if (node.text?.toString() != before) {
                changedAt = SystemClock.elapsedRealtime() - start
                break
            }
            Thread.sleep(25)
        }
        SpikeLog.log(
            "dump[$label]: ACTION_SET_TEXT returned $ok; node text changed after ${if (changedAt < 0) "never (1500 ms)" else "$changedAt ms"}; " +
                "newLen=${node.text?.length ?: -1}",
        )
    }
}
