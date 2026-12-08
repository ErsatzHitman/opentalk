package com.opentalk.android.testing

import com.opentalk.android.api.AudioCapture
import com.opentalk.android.api.CaptureException
import com.opentalk.android.api.CaptureSink
import com.opentalk.android.api.CuePlayer
import com.opentalk.android.api.Haptics
import com.opentalk.android.api.MediaFocus
import com.opentalk.android.api.VadAnalyzer
import com.opentalk.android.model.CapturedAudio
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.VadStats

/** Scriptable [AudioCapture]: `startFailure` makes `start` throw; `captured` is returned by `stop`. */
class FakeAudioCapture : AudioCapture {
    override var isActive: Boolean = false
        private set
    var startFailure: CaptureException? = null
    var captured: CapturedAudio = CapturedAudio(PcmAudio(ShortArray(0)), deviceLost = false)
    var sink: CaptureSink? = null
    val events = mutableListOf<String>()

    override suspend fun start(deviceId: Int?, discardLeadingMs: Long, sink: CaptureSink, timeoutMs: Long) {
        events += "start(device=$deviceId, discard=$discardLeadingMs, timeout=$timeoutMs)"
        startFailure?.let { throw it }
        this.sink = sink
        isActive = true
    }

    override suspend fun stop(): CapturedAudio {
        events += "stop"
        isActive = false
        return captured
    }

    override fun cancel() {
        events += "cancel"
        isActive = false
    }
}

/** [CaptureSink] that records what the capture layer reports. */
class RecordingCaptureSink : CaptureSink {
    val levels = mutableListOf<Float>()
    var silencedCount = 0
        private set
    var pcmCount = 0
        private set

    override fun onLevel(level: Float) {
        levels += level
    }

    override fun onPcm(frame: ShortArray, count: Int) {
        pcmCount += count
    }

    override fun onSilenced() {
        silencedCount++
    }
}

/** [VadAnalyzer] returning fixed stats; `trim` returns its input. */
class FakeVadAnalyzer(var stats: VadStats = VadStats(speechMs = 1_000, firstSpeechMs = 100, lastSpeechMs = 1_100)) : VadAnalyzer {
    override fun analyze(pcm: ShortArray): VadStats = stats
    override fun trim(pcm: PcmAudio, padMs: Long): PcmAudio = pcm
}

class FakeCuePlayer(override val startDurationMs: Long = 220) : CuePlayer {
    val events = mutableListOf<String>()
    override fun playStart() { events += "start" }
    override fun playStop() { events += "stop" }
    override fun release() { events += "release" }
}

class FakeHaptics : Haptics {
    val events = mutableListOf<String>()
    override fun start() { events += "start" }
    override fun stop() { events += "stop" }
    override fun cancel() { events += "cancel" }
    override fun error() { events += "error" }
}

class FakeMediaFocus(var grant: Boolean = true) : MediaFocus {
    val events = mutableListOf<String>()
    override fun acquire(): Boolean { events += "acquire"; return grant }
    override fun release() { events += "release" }
}
