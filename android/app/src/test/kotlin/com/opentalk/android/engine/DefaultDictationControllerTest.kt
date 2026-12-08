package com.opentalk.android.engine

import com.opentalk.android.api.AudioCapture
import com.opentalk.android.api.CaptureException
import com.opentalk.android.api.CaptureFailure
import com.opentalk.android.api.CaptureSink
import com.opentalk.android.api.CuePlayer
import com.opentalk.android.api.Haptics
import com.opentalk.android.api.MediaFocus
import com.opentalk.android.api.MicForeground
import com.opentalk.android.api.OnDeviceMode
import com.opentalk.android.api.SttService
import com.opentalk.android.model.CapturedAudio
import com.opentalk.android.model.CleanedText
import com.opentalk.android.model.CopyReason
import com.opentalk.android.model.HistoryStatus
import com.opentalk.android.model.Input
import com.opentalk.android.model.InsertResult
import com.opentalk.android.model.LlmError
import com.opentalk.android.model.MicEnsureResult
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.RetryInfo
import com.opentalk.android.model.RewriteState
import com.opentalk.android.model.SttConfig
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import com.opentalk.android.model.TargetApp
import com.opentalk.android.model.ToastAction
import com.opentalk.android.model.ToastKind
import com.opentalk.android.model.Transcript
import com.opentalk.android.model.UiPhase
import com.opentalk.android.model.VadStats
import com.opentalk.android.testing.FakeAudioCapture
import com.opentalk.android.testing.FakeClipboardWriter
import com.opentalk.android.testing.FakeClock
import com.opentalk.android.testing.FakeConfigRepository
import com.opentalk.android.testing.FakeCuePlayer
import com.opentalk.android.testing.FakeHaptics
import com.opentalk.android.testing.FakeHistoryStore
import com.opentalk.android.testing.FakeLlmClient
import com.opentalk.android.testing.FakeLog
import com.opentalk.android.testing.FakeMediaFocus
import com.opentalk.android.testing.FakeMicForeground
import com.opentalk.android.testing.FakeOnDeviceStt
import com.opentalk.android.testing.FakeSecretStore
import com.opentalk.android.testing.FakeSttService
import com.opentalk.android.testing.FakeTargetTracker
import com.opentalk.android.testing.FakeTextInserter
import com.opentalk.android.testing.FakeTextPipeline
import com.opentalk.android.testing.FakeVadAnalyzer
import com.opentalk.android.util.Routes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultDictationControllerTest {
    private val log = FakeLog()

    @Before
    fun installLog() {
        log.install()
    }

    @After
    fun uninstallLog() {
        log.uninstall()
    }

    private val notes = TargetApp("com.example.notes", "Notes", hasEditable = true, isSensitive = false)
    private val speech = PcmAudio(ShortArray(16_000) { 1_000 })

    /** All collaborators, wired the way [com.opentalk.android.AppGraph] wires the real ones. */
    private inner class Rig(scope: CoroutineScope, cfg: OtConfig) {
        /** Cross-collaborator call order. */
        val order = mutableListOf<String>()
        val clock = FakeClock()
        val config = FakeConfigRepository(cfg)
        val history = FakeHistoryStore()
        val sttFake = FakeSttService()
        val llm = FakeLlmClient()
        val text = FakeTextPipeline()
        val captureFake = FakeAudioCapture().also { it.captured = CapturedAudio(speech, deviceLost = false) }
        val vad = FakeVadAnalyzer()
        val cuesFake = FakeCuePlayer()
        val hapticsFake = FakeHaptics()
        val focusFake = FakeMediaFocus()
        val onDevice = FakeOnDeviceStt()
        val targets = FakeTargetTracker(notes)
        val inserter = FakeTextInserter(InsertResult.Inserted("com.example.notes", InsertResult.Inserted.Method.SET_TEXT))
        val clipboard = FakeClipboardWriter()
        val micFake = FakeMicForeground()

        var ensureGate: CompletableDeferred<Unit>? = null
        var startGate: CompletableDeferred<Unit>? = null
        var sttGate: CompletableDeferred<Unit>? = null
        var sttSurvivesCancel = false
        var sttLatencyMs = 0L
        var startError: Exception? = null
        var ensureError: Exception? = null

        val capture = object : AudioCapture by captureFake {
            override suspend fun start(deviceId: Int?, discardLeadingMs: Long, sink: CaptureSink, timeoutMs: Long) {
                order += "capture.start"
                startGate?.await()
                startError?.let { throw it }
                captureFake.start(deviceId, discardLeadingMs, sink, timeoutMs)
            }

            override suspend fun stop(): CapturedAudio {
                order += "capture.stop"
                return captureFake.stop()
            }

            override fun cancel() {
                order += "capture.cancel"
                captureFake.cancel()
            }
        }
        val cues = object : CuePlayer by cuesFake {
            override fun playStart() {
                order += "cue.start"
                cuesFake.playStart()
            }

            override fun playStop() {
                order += "cue.stop"
                cuesFake.playStop()
            }
        }
        val haptics = object : Haptics by hapticsFake {
            override fun start() { order += "haptic.start"; hapticsFake.start() }
            override fun stop() { order += "haptic.stop"; hapticsFake.stop() }
            override fun cancel() { order += "haptic.cancel"; hapticsFake.cancel() }
            override fun error() { order += "haptic.error"; hapticsFake.error() }
        }
        val mediaFocus = object : MediaFocus by focusFake {
            override fun acquire(): Boolean { order += "focus.acquire"; return focusFake.acquire() }
            override fun release() { order += "focus.release"; focusFake.release() }
        }
        val micForeground = object : MicForeground by micFake {
            override suspend fun ensure(): MicEnsureResult {
                order += "mic.ensure"
                ensureGate?.await()
                ensureError?.let { throw it }
                return micFake.ensure()
            }
        }
        val stt = object : SttService by sttFake {
            override suspend fun transcribe(audio: PcmAudio, cfg: OtConfig): Transcript {
                order += "stt"
                val gate = sttGate
                if (gate != null) {
                    if (sttSurvivesCancel) withContext(NonCancellable) { gate.await() } else gate.await()
                }
                clock.advance(sttLatencyMs)
                return sttFake.transcribe(audio, cfg)
            }
        }

        val controller = DefaultDictationController(
            scope = scope, config = config, secrets = FakeSecretStore(), history = history, stt = stt, llm = llm,
            text = text, capture = capture, vad = vad, cues = cues, haptics = haptics, mediaFocus = mediaFocus,
            onDevice = onDevice, targets = targets, inserter = inserter, clipboard = clipboard,
            micForeground = micForeground, clock = clock,
        )

        val state get() = controller.state.value
        val toast get() = state.toast

        suspend fun entries() = history.load(100)
    }

    private fun runRig(cfg: OtConfig = OtConfig(), block: suspend TestScope.(Rig) -> Unit) = runTest {
        block(Rig(backgroundScope, cfg))
    }

    private fun Rig.dispatch(input: Input) = controller.dispatch(input)

    private suspend fun TestScope.tap(rig: Rig) {
        rig.controller.dispatch(Input.BubbleTap)
        runCurrent()
    }

    /** Taps to start, then to stop, and lets the job finish. */
    private suspend fun TestScope.dictate(rig: Rig) {
        tap(rig)
        tap(rig)
        runCurrent()
    }

    // ---- happy path ----

    @Test
    fun `happy path inserts the text and writes an OK history entry`() = runRig { rig ->
        rig.sttLatencyMs = 840
        rig.dispatch(Input.BubbleTap)
        assertEquals("PREPARING is immediate", UiPhase.PREPARING, rig.state.phase)
        runCurrent()
        assertEquals(UiPhase.RECORDING, rig.state.phase)
        assertTrue(rig.state.micLive)
        assertEquals(notes, rig.state.target)

        rig.dispatch(Input.BubbleTap)
        assertEquals("THINKING is immediate", UiPhase.THINKING, rig.state.phase)
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertNull(rig.toast)
        assertNull(rig.state.target)

        assertEquals(1, rig.inserter.inserts.size)
        val (inserted, opts) = rig.inserter.inserts.single()
        assertEquals("hello world", inserted)
        assertTrue(opts.smartSpacing)
        assertFalse(opts.keepInClipboard)
        assertEquals(notes, opts.target)

        val e = rig.entries().single()
        assertEquals(HistoryStatus.OK, e.status)
        assertEquals("hello world", e.text)
        assertEquals("hello world", e.raw)
        assertEquals("openai", e.provider)
        assertEquals("fake-model", e.model)
        assertEquals("duration is the VAD speech ms, not wall time", 1_000L, e.durationMs)
        assertEquals("latency is stop to delivered", 840L, e.latencyMs)
        assertEquals("com.example.notes", e.appExe)
        assertEquals("Notes", e.appName)
        assertNull(e.error)
        assertTrue(e.id > 0)
        assertEquals(1, rig.sttFake.prewarmCount)
        assertEquals(1, rig.llm.prewarmCount)
        assertNull(rig.controller.retryInfo.value)
    }

    @Test
    fun `history fields carry the cleanup and rewrite results`() = runRig { rig ->
        rig.text.result = { raw ->
            CleanedText(raw, "Hello, world.", aiCleaned = true, cleanupError = LlmError.Timeout, cleanupMs = 5,
                rewrite = RewriteState.Done, rewriteMs = 7, original = "hello world")
        }
        dictate(rig)
        val e = rig.entries().single()
        assertEquals("Hello, world.", e.text)
        assertEquals("hello world", e.raw)
        assertTrue(e.aiCleaned)
        assertTrue(e.cleanupFailed)
        assertTrue(e.rewritten)
        assertEquals("hello world", e.original)
    }

    @Test
    fun `cue haptic and focus calls are ordered`() = runRig { rig ->
        tap(rig)
        assertEquals(
            listOf("mic.ensure", "focus.acquire", "capture.start", "haptic.start", "cue.start"),
            rig.order,
        )
        assertEquals("the leading discard covers the start cue plus 40 ms", "start(device=null, discard=260, timeout=5000)", rig.captureFake.events.single())
        rig.order.clear()
        tap(rig)
        assertEquals(
            "the recorder stops first, so the stop cue is not recorded; the media resumes after the cue",
            listOf("haptic.stop", "capture.stop", "cue.stop", "focus.release", "stt"),
            rig.order,
        )
    }

    @Test
    fun `without cues or media pause neither is touched`() = runRig(OtConfig(audioCues = false, pauseMedia = false)) { rig ->
        dictate(rig)
        assertTrue(rig.cuesFake.events.isEmpty())
        assertTrue(rig.focusFake.events.isEmpty())
        assertEquals("start(device=null, discard=0, timeout=5000)", rig.captureFake.events.first())
        assertEquals(1, rig.entries().size)
    }

    @Test
    fun `the configured mic device is passed to the capture`() = runRig(OtConfig(micDeviceAndroid = 7)) { rig ->
        tap(rig)
        assertTrue(rig.captureFake.events.single().startsWith("start(device=7"))
    }

    // ---- nothing to transcribe ----

    @Test
    fun `silence gives we didn't catch that and stores nothing`() = runRig { rig ->
        rig.vad.stats = VadStats(speechMs = 50, firstSpeechMs = null, lastSpeechMs = null)
        dictate(rig)
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertEquals("We didn't catch that", rig.toast?.title)
        assertEquals(ToastKind.Error(false), rig.toast?.kind)
        assertTrue(rig.inserter.inserts.isEmpty())
        assertTrue("STT is never called for silence", rig.sttFake.transcribed.isEmpty())
        assertTrue(rig.entries().isEmpty())
        assertNull(rig.controller.retryInfo.value)
    }

    @Test
    fun `saveDiscarded writes a DISCARDED row and keeps the untrimmed audio for recovery`() = runRig(OtConfig(saveDiscarded = true)) { rig ->
        rig.vad.stats = VadStats(speechMs = 50, firstSpeechMs = null, lastSpeechMs = null)
        dictate(rig)
        val e = rig.entries().single()
        assertEquals(HistoryStatus.DISCARDED, e.status)
        assertEquals(50L, e.durationMs)
        assertEquals("", e.text)
        assertEquals(RetryInfo(e.id, discarded = true), rig.controller.retryInfo.value)
        assertTrue(rig.state.canRetry)
        assertEquals("We didn't catch that", rig.toast?.title)
        assertNull("no retry arrow for discards", rig.toast?.action)
        assertEquals(ToastKind.Error(false), rig.toast?.kind)

        // "Recover recording": the audio is sent as is (VAD not re-run) and the result is delivered.
        rig.vad.stats = VadStats(speechMs = 1_000, firstSpeechMs = 0, lastSpeechMs = 1_000)
        assertTrue(rig.controller.retryEntry(e.id))
        runCurrent()
        assertEquals(1, rig.sttFake.transcribed.size)
        assertEquals(speech.samples.size, rig.sttFake.transcribed.single().samples.size)
        assertEquals("hello world", rig.inserter.inserts.single().first)
        assertNull(rig.controller.retryInfo.value)
    }

    @Test
    fun `a discard keeps no audio when keepFailedAudio is off`() = runRig(OtConfig(saveDiscarded = true, keepFailedAudio = false)) { rig ->
        rig.vad.stats = VadStats(speechMs = 50, firstSpeechMs = null, lastSpeechMs = null)
        dictate(rig)
        assertEquals(HistoryStatus.DISCARDED, rig.entries().single().status)
        assertNull(rig.controller.retryInfo.value)
    }

    @Test
    fun `a discard without a history row cannot be recovered`() = runRig(OtConfig(saveDiscarded = true, historyEnabled = false)) { rig ->
        rig.vad.stats = VadStats(speechMs = 50, firstSpeechMs = null, lastSpeechMs = null)
        dictate(rig)
        assertTrue(rig.entries().isEmpty())
        assertNull(rig.controller.retryInfo.value)
    }

    @Test
    fun `STT no speech is a discard`() = runRig(OtConfig(saveDiscarded = true)) { rig ->
        rig.sttFake.failure = SttException(SttErrorCode.NO_SPEECH, "No speech")
        dictate(rig)
        assertEquals("We didn't catch that", rig.toast?.title)
        val e = rig.entries().single()
        assertEquals(HistoryStatus.DISCARDED, e.status)
        assertEquals(RetryInfo(e.id, true), rig.controller.retryInfo.value)
    }

    @Test
    fun `empty cleaned text is a discard and not an insert`() = runRig(OtConfig(saveDiscarded = true)) { rig ->
        rig.text.result = { raw -> CleanedText(raw, "", false, null, 0, RewriteState.None, 0, null) }
        dictate(rig)
        assertTrue(rig.inserter.inserts.isEmpty())
        assertEquals("We didn't catch that", rig.toast?.title)
        val e = rig.entries().single()
        assertEquals(HistoryStatus.DISCARDED, e.status)
        assertEquals("the raw transcript is kept", "hello world", e.raw)
    }

    @Test
    fun `a bare rewrite phrase shows nothing to rewrite`() = runRig(OtConfig(saveDiscarded = true)) { rig ->
        rig.text.result = { raw -> CleanedText(raw, "", false, null, 0, RewriteState.NothingToRewrite, 0, null) }
        dictate(rig)
        assertEquals("Nothing to rewrite", rig.toast?.title)
        assertTrue(rig.inserter.inserts.isEmpty())
        assertEquals(HistoryStatus.DISCARDED, rig.entries().single().status)
        assertNull("no recover for a bare phrase", rig.controller.retryInfo.value)
    }

    // ---- STT failures and retry ----

    @Test
    fun `STT failure writes a FAILED row fills the retry slot and shows a retry toast`() = runRig { rig ->
        rig.sttFake.failure = SttException(SttErrorCode.TIMEOUT, "Timed out", "detail")
        dictate(rig)
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertEquals("Connection problem", rig.toast?.title)
        assertEquals(ToastKind.Error(true), rig.toast?.kind)
        assertEquals(ToastAction.Retry, rig.toast?.action)
        assertTrue(rig.state.canRetry)
        val failed = rig.entries().single()
        assertEquals(HistoryStatus.FAILED, failed.status)
        assertEquals("Timed out", failed.error)
        assertEquals(1_000L, failed.durationMs)
        assertEquals("the row is written first, then the slot is keyed by its id", RetryInfo(failed.id, false), rig.controller.retryInfo.value)
        assertTrue(rig.inserter.inserts.isEmpty())
    }

    @Test
    fun `retryLast succeeds clears the slot and does not re-run VAD or recording`() = runRig { rig ->
        rig.sttFake.failure = SttException(SttErrorCode.TIMEOUT, "Timed out")
        dictate(rig)
        rig.sttFake.failure = null
        rig.order.clear()
        rig.captureFake.events.clear()

        rig.controller.retryLast()
        assertEquals(UiPhase.THINKING, rig.state.phase)
        assertNull("retrying takes the slot", rig.controller.retryInfo.value)
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertEquals("hello world", rig.inserter.inserts.single().first)
        assertTrue("no recorder is started for a retry", rig.captureFake.events.isEmpty())
        assertFalse(rig.order.contains("capture.start"))
        assertNull(rig.toast)
        assertNull(rig.controller.retryInfo.value)
        assertFalse(rig.state.canRetry)
        assertEquals(listOf(HistoryStatus.OK, HistoryStatus.FAILED), rig.entries().sortedByDescending { it.id }.map { it.status })
    }

    @Test
    fun `a second failure refills the slot with the new row`() = runRig { rig ->
        rig.sttFake.failure = SttException(SttErrorCode.UNREACHABLE, "down")
        dictate(rig)
        val first = rig.controller.retryInfo.value!!
        rig.controller.retryLast()
        runCurrent()
        val second = rig.controller.retryInfo.value!!
        assertTrue(second.entryId != first.entryId)
        assertEquals("another FAILED entry, as on desktop", 2, rig.entries().count { it.status == HistoryStatus.FAILED })
        assertEquals(second.entryId, rig.entries().first().id)
        assertEquals("Connection problem", rig.toast?.title)
    }

    @Test
    fun `retryEntry only starts for the matching row and only when idle`() = runRig { rig ->
        rig.sttFake.failure = SttException(SttErrorCode.TIMEOUT, "t")
        dictate(rig)
        val id = rig.controller.retryInfo.value!!.entryId!!
        assertFalse("another row does not match", rig.controller.retryEntry(id + 1))
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertNotNull(rig.controller.retryInfo.value)

        // while recording, retrying is refused
        tap(rig)
        assertEquals(UiPhase.RECORDING, rig.state.phase)
        assertFalse(rig.controller.retryEntry(id))
        rig.controller.retryLast()
        assertEquals(UiPhase.RECORDING, rig.state.phase)
        rig.dispatch(Input.Cancel)
        runCurrent()

        rig.sttFake.failure = null
        assertTrue(rig.controller.retryEntry(id))
        runCurrent()
        assertEquals("hello world", rig.inserter.inserts.single().first)
        assertFalse("the slot is single use", rig.controller.retryEntry(id))
    }

    @Test
    fun `retryLast with an empty slot does nothing`() = runRig { rig ->
        rig.controller.retryLast()
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertTrue(rig.sttFake.transcribed.isEmpty())
        assertFalse(rig.controller.retryEntry(1))
    }

    @Test
    fun `NOT_CONFIGURED and AUTH_FAILED open the stt route and have no retry arrow but keep the audio`() = runRig { rig ->
        for (code in listOf(SttErrorCode.NOT_CONFIGURED, SttErrorCode.AUTH_FAILED)) {
            rig.sttFake.failure = SttException(code, "x")
            dictate(rig)
            assertEquals(ToastAction.OpenRoute(Routes.STT), rig.toast?.action)
            assertEquals(ToastKind.Error(false), rig.toast?.kind)
            assertNotNull("the audio is kept so Retry works after fixing the key", rig.controller.retryInfo.value)
        }
        assertEquals("Check your API key", rig.toast?.title)
    }

    @Test
    fun `keepFailedAudio off keeps no audio and shows no arrow`() = runRig(OtConfig(keepFailedAudio = false)) { rig ->
        rig.sttFake.failure = SttException(SttErrorCode.TIMEOUT, "t")
        dictate(rig)
        assertNull(rig.controller.retryInfo.value)
        assertFalse(rig.state.canRetry)
        assertEquals(ToastKind.Error(false), rig.toast?.kind)
        assertNull(rig.toast?.action)
        assertEquals("the FAILED row is still written", HistoryStatus.FAILED, rig.entries().single().status)
    }

    @Test
    fun `turning keepFailedAudio off drops the held audio`() = runRig { rig ->
        rig.sttFake.failure = SttException(SttErrorCode.TIMEOUT, "t")
        dictate(rig)
        assertNotNull(rig.controller.retryInfo.value)
        rig.config.update { it.copy(keepFailedAudio = false) }
        runCurrent()
        assertNull(rig.controller.retryInfo.value)
        assertFalse(rig.state.canRetry)
        rig.controller.retryLast()
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
    }

    @Test
    fun `a new successful dictation clears an older failure`() = runRig { rig ->
        rig.sttFake.failure = SttException(SttErrorCode.TIMEOUT, "t")
        dictate(rig)
        assertNotNull(rig.controller.retryInfo.value)
        rig.sttFake.failure = null
        dictate(rig)
        assertNull(rig.controller.retryInfo.value)
    }

    @Test
    fun `history disabled writes no rows but a failure still offers retry`() = runRig(OtConfig(historyEnabled = false)) { rig ->
        rig.sttFake.failure = SttException(SttErrorCode.TIMEOUT, "t")
        dictate(rig)
        assertTrue(rig.entries().isEmpty())
        assertEquals(RetryInfo(null, false), rig.controller.retryInfo.value)
        assertEquals(ToastAction.Retry, rig.toast?.action)
    }

    // ---- privacy epochs ----

    @Test
    fun `history revoked while a job runs is never written even when turned back on`() = runRig { rig ->
        rig.sttGate = CompletableDeferred()
        dictate(rig)
        assertEquals(UiPhase.THINKING, rig.state.phase)
        rig.config.update { it.copy(historyEnabled = false) }
        runCurrent()
        rig.config.update { it.copy(historyEnabled = true) }
        runCurrent()
        rig.sttGate!!.complete(Unit)
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertEquals("the text was still delivered", 1, rig.inserter.inserts.size)
        assertTrue("but the stale job could not write history", rig.entries().isEmpty())

        // a job started afterwards writes normally
        rig.sttGate = null
        dictate(rig)
        assertEquals(1, rig.entries().size)
    }

    @Test
    fun `audio revoked while a job runs is not kept after a failure`() = runRig { rig ->
        rig.sttGate = CompletableDeferred()
        rig.sttFake.failure = SttException(SttErrorCode.TIMEOUT, "t")
        dictate(rig)
        rig.config.update { it.copy(keepFailedAudio = false) }
        runCurrent()
        rig.config.update { it.copy(keepFailedAudio = true) }
        runCurrent()
        rig.sttGate!!.complete(Unit)
        runCurrent()
        assertNull(rig.controller.retryInfo.value)
        assertEquals(ToastKind.Error(false), rig.toast?.kind)
        assertEquals(1, rig.entries().size)
    }

    // ---- cancel ----

    @Test
    fun `cancel while recording releases everything without a cue`() = runRig { rig ->
        tap(rig)
        rig.order.clear()
        rig.dispatch(Input.CancelTap)
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertEquals(listOf("capture.cancel", "focus.release", "haptic.cancel"), rig.order)
        assertEquals(listOf("start"), rig.cuesFake.events)
        assertNull(rig.toast)
        assertTrue(rig.entries().isEmpty())
        assertEquals(0f, rig.controller.level.current(), 0f)
    }

    @Test
    fun `cancel while preparing aborts the start sequence`() = runRig { rig ->
        rig.ensureGate = CompletableDeferred()
        rig.dispatch(Input.BubbleTap)
        runCurrent()
        assertEquals(UiPhase.PREPARING, rig.state.phase)
        rig.dispatch(Input.Cancel)
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        rig.ensureGate!!.complete(Unit)
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertFalse("the recorder never starts for a cancelled session", rig.order.contains("capture.start"))
        assertTrue(rig.cuesFake.events.isEmpty())
    }

    @Test
    fun `cancel while the recorder is starting discards it and the late start is ignored`() = runRig { rig ->
        rig.startGate = CompletableDeferred()
        rig.dispatch(Input.BubbleTap)
        runCurrent()
        assertTrue(rig.order.contains("capture.start"))
        rig.dispatch(Input.CancelTap)
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertTrue(rig.order.contains("focus.release"))
        rig.startGate!!.complete(Unit)
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertTrue("no start cue for a cancelled start", rig.cuesFake.events.isEmpty())
        assertEquals(1, rig.order.count { it == "focus.release" })
    }

    @Test
    fun `cancel while thinking drops the result`() = runRig { rig ->
        rig.sttGate = CompletableDeferred()
        dictate(rig)
        assertEquals(UiPhase.THINKING, rig.state.phase)
        rig.dispatch(Input.CancelTap)
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        rig.sttGate!!.complete(Unit)
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertTrue(rig.inserter.inserts.isEmpty())
        assertTrue(rig.entries().isEmpty())
        assertNull(rig.toast)
        assertNull(rig.controller.retryInfo.value)
    }

    @Test
    fun `a stale job result never touches the next dictation`() = runRig { rig ->
        rig.sttGate = CompletableDeferred()
        rig.sttSurvivesCancel = true // the HTTP result arrives even though the job was cancelled
        dictate(rig)
        rig.dispatch(Input.CancelTap)
        runCurrent()
        // dictation 2 starts and is recording while the first one's result is still on its way
        tap(rig)
        assertEquals(UiPhase.RECORDING, rig.state.phase)
        rig.sttGate!!.complete(Unit)
        runCurrent()
        assertEquals("the stale result must not end the new recording", UiPhase.RECORDING, rig.state.phase)
        assertTrue("and nothing of it is inserted or stored", rig.inserter.inserts.isEmpty() && rig.entries().isEmpty())
        assertNull(rig.toast)
    }

    @Test
    fun `taps while thinking are ignored`() = runRig { rig ->
        rig.sttGate = CompletableDeferred()
        dictate(rig)
        tap(rig)
        tap(rig)
        assertEquals(UiPhase.THINKING, rig.state.phase)
        rig.sttGate!!.complete(Unit)
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertEquals("no queued dictation was started", 1, rig.captureFake.events.count { it.startsWith("start") })
    }

    @Test
    fun `external bookkeeping inputs are ignored`() = runRig { rig ->
        tap(rig)
        for (input in listOf(Input.JobDone, Input.StartFailed, Input.RetryStart)) {
            rig.dispatch(input)
            runCurrent()
            assertEquals(input.toString(), UiPhase.RECORDING, rig.state.phase)
        }
    }

    @Test
    fun `stop requested while the recorder is starting is honoured once it is live`() = runRig { rig ->
        rig.ensureGate = CompletableDeferred()
        rig.dispatch(Input.BubbleTap)
        runCurrent()
        rig.dispatch(Input.BubbleTap) // stop before the microphone is live
        assertEquals(UiPhase.THINKING, rig.state.phase)
        rig.ensureGate!!.complete(Unit)
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertTrue("no start cue and therefore no stop cue", rig.cuesFake.events.isEmpty())
        assertEquals(1, rig.inserter.inserts.size)
        assertEquals(1, rig.order.count { it == "focus.release" })
    }

    @Test
    fun `stop during preparing then the microphone check failing returns to idle with the toast`() = runRig { rig ->
        rig.ensureGate = CompletableDeferred()
        rig.micFake.result = MicEnsureResult.NO_PERMISSION
        rig.dispatch(Input.BubbleTap)
        runCurrent()
        rig.dispatch(Input.BubbleTap) // stop before the microphone is live
        assertEquals(UiPhase.THINKING, rig.state.phase)
        rig.ensureGate!!.complete(Unit)
        runCurrent()
        assertEquals("not stuck thinking", UiPhase.IDLE, rig.state.phase)
        assertEquals("Allow microphone access", rig.toast?.title)
        rig.micFake.result = MicEnsureResult.READY
        tap(rig)
        assertEquals("a new dictation can start", UiPhase.RECORDING, rig.state.phase)
    }

    @Test
    fun `stop during preparing then capture start failing returns to idle`() = runRig { rig ->
        rig.startGate = CompletableDeferred()
        rig.startError = CaptureException(CaptureFailure.NO_PERMISSION, "no permission")
        rig.dispatch(Input.BubbleTap)
        runCurrent()
        rig.dispatch(Input.BubbleTap)
        assertEquals(UiPhase.THINKING, rig.state.phase)
        rig.startGate!!.complete(Unit)
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertEquals("Allow microphone access", rig.toast?.title)
        rig.startError = null
        rig.startGate = null
        tap(rig)
        assertEquals(UiPhase.RECORDING, rig.state.phase)
    }

    @Test
    fun `shutdown cancels a recording and releases the microphone and focus`() = runRig { rig ->
        tap(rig)
        rig.order.clear()
        rig.controller.shutdown()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertTrue(rig.order.contains("capture.cancel"))
        assertTrue(rig.order.contains("focus.release"))
        rig.dispatch(Input.BubbleTap)
        runCurrent()
        assertEquals("a shut down controller ignores input", UiPhase.IDLE, rig.state.phase)
    }

    @Test
    fun `a cancel on service destroy leaves the controller usable for the next service start`() = runRig { rig ->
        tap(rig)
        assertEquals(UiPhase.RECORDING, rig.state.phase)
        rig.dispatch(Input.Cancel) // what BubbleService.onDestroy does
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertTrue(rig.order.contains("capture.cancel"))
        // start, destroy, start, Toggle: the second service's toggle must still record
        rig.dispatch(Input.Toggle)
        runCurrent()
        assertEquals(UiPhase.RECORDING, rig.state.phase)
        assertTrue(rig.state.micLive)
    }

    @Test
    fun `an unexpected exception in the start sequence fails the start instead of sticking in PREPARING`() = runRig { rig ->
        rig.ensureError = IllegalStateException("startForeground blew up")
        tap(rig)
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertEquals("Something went wrong", rig.toast?.title)
        rig.ensureError = null
        tap(rig)
        assertEquals("the controller is still usable", UiPhase.RECORDING, rig.state.phase)
    }

    @Test
    fun `a cancelled session start never kills the recorder of the session that replaced it`() = runRig { rig ->
        rig.startGate = CompletableDeferred()
        tap(rig) // session A is inside capture.start
        rig.dispatch(Input.Cancel)
        runCurrent()
        assertEquals(1, rig.order.count { it == "capture.cancel" })
        tap(rig) // session B begins while A's start is still unwinding
        rig.startGate!!.complete(Unit) // A returns from start: its stale branch must not cancel B
        runCurrent()
        assertEquals(UiPhase.RECORDING, rig.state.phase)
        assertTrue(rig.state.micLive)
        assertEquals("the late cleanup of A did not cancel again", 1, rig.order.count { it == "capture.cancel" })
    }

    // ---- the cap timer ----

    @Test
    fun `the cap timer stops the recording at 300000 ms of virtual time`() = runRig { rig ->
        tap(rig)
        assertEquals(UiPhase.RECORDING, rig.state.phase)
        advanceTimeBy(299_999)
        runCurrent()
        assertEquals(UiPhase.RECORDING, rig.state.phase)
        advanceTimeBy(1)
        runCurrent()
        assertEquals("delivered after the cap", 1, rig.inserter.inserts.size)
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertEquals("Recording limit reached", rig.toast?.title)
        assertEquals(1, rig.entries().size)
    }

    @Test
    fun `a manual stop cancels the cap timer`() = runRig { rig ->
        dictate(rig)
        advanceTimeBy(400_000)
        runCurrent()
        assertNull(rig.toast)
        assertEquals(1, rig.inserter.inserts.size)
    }

    @Test
    fun `the limit notice comes after the Copied toast when the text was only copied`() = runRig { rig ->
        rig.inserter.result = InsertResult.CopiedOnly(CopyReason.NO_TEXT_FIELD)
        tap(rig)
        advanceTimeBy(300_000)
        runCurrent()
        assertEquals("Copied", rig.toast?.title)
        rig.controller.dismissToast(rig.toast!!.id)
        assertEquals("Recording limit reached", rig.toast?.title)
    }

    // ---- start failures ----

    @Test
    fun `capture timeout shows microphone unavailable and returns to idle`() = runRig { rig ->
        rig.startError = CaptureException(CaptureFailure.TIMEOUT, "timed out")
        tap(rig)
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertEquals("Microphone unavailable", rig.toast?.title)
        assertEquals(ToastKind.Error(false), rig.toast?.kind)
        assertTrue(rig.cuesFake.events.isEmpty())
        assertTrue("the focus taken for the recording is released", rig.order.contains("focus.release"))
        assertTrue(rig.order.contains("haptic.error"))
        assertEquals(0, rig.micFake.invalidated)
        // and a new attempt works
        rig.startError = null
        tap(rig)
        assertEquals(UiPhase.RECORDING, rig.state.phase)
        assertNull("starting clears the old toast", rig.toast)
    }

    @Test
    fun `capture without permission opens onboarding`() = runRig { rig ->
        rig.startError = CaptureException(CaptureFailure.NO_PERMISSION, "no permission")
        tap(rig)
        assertEquals("Allow microphone access", rig.toast?.title)
        assertEquals(ToastAction.OpenRoute(Routes.ONBOARDING), rig.toast?.action)
        assertEquals(UiPhase.IDLE, rig.state.phase)
    }

    @Test
    fun `a capture start that reports silenced invalidates the promotion`() = runRig { rig ->
        rig.startError = CaptureException(CaptureFailure.SILENCED, "silenced")
        tap(rig)
        assertEquals("Microphone unavailable", rig.toast?.title)
        assertEquals(1, rig.micFake.invalidated)
    }

    @Test
    fun `an unexpected capture exception is reported as microphone unavailable`() = runRig { rig ->
        rig.startError = IllegalStateException("boom")
        tap(rig)
        assertEquals("Microphone unavailable", rig.toast?.title)
        assertEquals(UiPhase.IDLE, rig.state.phase)
    }

    @Test
    fun `onSilenced gives microphone unavailable invalidates and never says we didn't catch that`() = runRig { rig ->
        tap(rig)
        assertEquals(UiPhase.RECORDING, rig.state.phase)
        rig.order.clear()
        rig.captureFake.sink!!.onSilenced()
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertEquals("Microphone unavailable", rig.toast?.title)
        assertEquals(1, rig.micFake.invalidated)
        assertTrue(rig.order.contains("capture.cancel"))
        assertTrue(rig.order.contains("focus.release"))
        assertFalse("no job ran", rig.order.contains("stt") || rig.order.contains("capture.stop"))
        assertFalse(rig.cuesFake.events.contains("stop"))
        assertTrue(rig.entries().isEmpty())
        assertTrue(rig.inserter.inserts.isEmpty())
        assertTrue(log.messages().none { it.contains("catch") })
    }

    @Test
    fun `a late onSilenced after the stop is ignored`() = runRig { rig ->
        rig.sttGate = CompletableDeferred()
        dictate(rig)
        assertEquals(UiPhase.THINKING, rig.state.phase)
        rig.captureFake.sink!!.onSilenced()
        runCurrent()
        assertEquals(UiPhase.THINKING, rig.state.phase)
        assertEquals(0, rig.micFake.invalidated)
        rig.sttGate!!.complete(Unit)
        runCurrent()
        assertEquals(1, rig.inserter.inserts.size)
    }

    @Test
    fun `ensure results map to tappable toasts and nothing is recorded`() = runRig { rig ->
        rig.micFake.result = MicEnsureResult.NEEDS_APP_OPEN
        tap(rig)
        assertEquals("Open OpenTalk to enable the microphone", rig.toast?.title)
        assertEquals(ToastAction.OpenRoute(Routes.HOME), rig.toast?.action)
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertTrue(rig.captureFake.events.isEmpty())
        assertFalse("focus is only taken after the microphone may record", rig.order.contains("focus.acquire"))

        rig.micFake.result = MicEnsureResult.NO_PERMISSION
        tap(rig)
        assertEquals("Allow microphone access", rig.toast?.title)
        assertEquals(ToastAction.OpenRoute(Routes.ONBOARDING), rig.toast?.action)
        assertEquals(UiPhase.IDLE, rig.state.phase)

        rig.micFake.result = MicEnsureResult.READY
        tap(rig)
        assertEquals(UiPhase.RECORDING, rig.state.phase)
    }

    @Test
    fun `preflight failure shows the add your key toast that opens the stt route`() = runRig { rig ->
        rig.sttFake.preflightFailure = SttException(SttErrorCode.NOT_CONFIGURED, "no key")
        tap(rig)
        assertEquals("Add your OpenAI key", rig.toast?.title)
        assertEquals(ToastAction.OpenRoute(Routes.STT), rig.toast?.action)
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertEquals("nothing else is touched", 0, rig.micFake.ensureCount)
        assertTrue(rig.captureFake.events.isEmpty())
    }

    @Test
    fun `preflight names the configured provider and a custom server asks for setup`() = runRig(OtConfig(stt = SttConfig(provider = "groq"))) { rig ->
        rig.sttFake.preflightFailure = SttException(SttErrorCode.NOT_CONFIGURED, "no key")
        tap(rig)
        assertEquals("Add your Groq key", rig.toast?.title)
        rig.config.update { it.copy(stt = it.stt.copy(provider = "custom")) }
        tap(rig)
        assertEquals("Set up speech-to-text", rig.toast?.title)
    }

    // ---- delivery toasts ----

    @Test
    fun `no text field gives the Copied toast and only that`() = runRig { rig ->
        rig.inserter.result = InsertResult.CopiedOnly(CopyReason.NO_TEXT_FIELD)
        dictate(rig)
        assertEquals("Copied", rig.toast?.title)
        assertEquals(ToastKind.Copied, rig.toast?.kind)
        assertEquals(1_600L, rig.toast?.holdMs)
        rig.controller.dismissToast(rig.toast!!.id)
        assertNull("no second card", rig.toast)
        assertEquals(HistoryStatus.OK, rig.entries().single().status)
    }

    @Test
    fun `an unverified insert shows only Copied and never retries`() = runRig { rig ->
        rig.inserter.result = InsertResult.CopiedOnly(CopyReason.INSERT_UNVERIFIED)
        dictate(rig)
        assertEquals("Copied", rig.toast?.title)
        rig.controller.dismissToast(rig.toast!!.id)
        assertNull(rig.toast)
        assertEquals(1, rig.inserter.inserts.size)
    }

    @Test
    fun `a disabled accessibility service gives Copied then the tappable onboarding toast`() = runRig { rig ->
        rig.inserter.result = InsertResult.CopiedOnly(CopyReason.SERVICE_DISABLED)
        dictate(rig)
        assertEquals("Copied", rig.toast?.title)
        rig.controller.dismissToast(rig.toast!!.id)
        assertEquals("Copied: turn on typing to insert", rig.toast?.title)
        assertEquals(ToastAction.OpenRoute(Routes.ONBOARDING), rig.toast?.action)
        rig.controller.dismissToast(rig.toast!!.id)
        assertNull(rig.toast)
    }

    @Test
    fun `a sensitive field or a failed insert gives Copied then couldn't paste`() = runRig { rig ->
        for (reason in listOf(CopyReason.SENSITIVE_FIELD, CopyReason.INSERT_FAILED)) {
            rig.inserter.result = InsertResult.CopiedOnly(reason)
            dictate(rig)
            assertEquals("Copied", rig.toast?.title)
            rig.controller.dismissToast(rig.toast!!.id)
            assertEquals(reason.toString(), "Couldn't paste", rig.toast?.title)
            rig.controller.dismissToast(rig.toast!!.id)
        }
    }

    @Test
    fun `a failed clipboard gives couldn't paste only`() = runRig { rig ->
        rig.inserter.result = InsertResult.ClipboardFailed
        dictate(rig)
        assertEquals("Couldn't paste", rig.toast?.title)
        assertEquals(HistoryStatus.OK, rig.entries().single().status)
    }

    @Test
    fun `auto paste off copies the text and shows Copied`() = runRig(OtConfig(autoPaste = false)) { rig ->
        dictate(rig)
        assertTrue("the inserter is not used", rig.inserter.inserts.isEmpty())
        assertEquals(listOf("hello world" to true), rig.clipboard.writes)
        assertEquals("Copied", rig.toast?.title)
        assertEquals(HistoryStatus.OK, rig.entries().single().status)
    }

    @Test
    fun `auto paste off with a failing clipboard says couldn't paste`() = runRig(OtConfig(autoPaste = false)) { rig ->
        rig.clipboard.succeed = false
        dictate(rig)
        assertEquals("Couldn't paste", rig.toast?.title)
    }

    @Test
    fun `the insert is retargeted to the app in front at paste time`() = runRig { rig ->
        tap(rig)
        val chat = TargetApp("com.example.chat", "Chat", hasEditable = true, isSensitive = false)
        rig.targets.set(chat)
        tap(rig)
        assertEquals(chat, rig.inserter.inserts.single().second.target)
        assertEquals("com.example.chat", rig.entries().single().appExe)
    }

    @Test
    fun `a rewrite fallback shows its card and wins over the recording limit`() = runRig { rig ->
        rig.text.result = { raw ->
            CleanedText(raw, raw, false, null, 0, RewriteState.Failed(LlmError.Http(401, "x")), 0, null)
        }
        tap(rig)
        advanceTimeBy(300_000)
        runCurrent()
        assertEquals("Check your AI key", rig.toast?.title)
        assertEquals(ToastAction.OpenRoute(Routes.CLEANUP), rig.toast?.action)
        assertEquals(1, rig.inserter.inserts.size)
    }

    @Test
    fun `a paste problem wins over a rewrite fallback`() = runRig { rig ->
        rig.inserter.result = InsertResult.CopiedOnly(CopyReason.SERVICE_DISABLED)
        rig.text.result = { raw ->
            CleanedText(raw, raw, false, null, 0, RewriteState.Failed(LlmError.Timeout), 0, null)
        }
        dictate(rig)
        rig.controller.dismissToast(rig.toast!!.id) // Copied
        assertEquals("Copied: turn on typing to insert", rig.toast?.title)
        rig.controller.dismissToast(rig.toast!!.id)
        assertNull("at most one error card", rig.toast)
    }

    @Test
    fun `toasts expire on their own when nobody dismisses them`() = runRig { rig ->
        rig.inserter.result = InsertResult.CopiedOnly(CopyReason.NO_TEXT_FIELD)
        dictate(rig)
        assertEquals("Copied", rig.toast?.title)
        advanceTimeBy(1_600 + 2_000 + 1)
        runCurrent()
        assertNull(rig.toast)
    }

    @Test
    fun `dismissing an old toast id does nothing`() = runRig { rig ->
        rig.inserter.result = InsertResult.CopiedOnly(CopyReason.NO_TEXT_FIELD)
        dictate(rig)
        val id = rig.toast!!.id
        rig.controller.dismissToast(id + 99)
        assertEquals(id, rig.toast?.id)
        rig.controller.dismissToast(id)
        assertNull(rig.toast)
    }

    @Test
    fun `toast ids increase`() = runRig { rig ->
        rig.inserter.result = InsertResult.CopiedOnly(CopyReason.NO_TEXT_FIELD)
        dictate(rig)
        val first = rig.toast!!.id
        dictate(rig)
        assertTrue(rig.toast!!.id > first)
        assertTrue(first > 0)
    }

    // ---- level ----

    @Test
    fun `the level source follows the capture sink while recording`() = runRig { rig ->
        assertEquals(0f, rig.controller.level.current(), 0f)
        tap(rig)
        rig.captureFake.sink!!.onLevel(0.5f)
        assertEquals(0.5f, rig.controller.level.current(), 0f)
        rig.captureFake.sink!!.onLevel(7f)
        assertEquals("clamped to 0..1", 1f, rig.controller.level.current(), 0f)
        tap(rig)
        assertEquals("zero once the recording stopped", 0f, rig.controller.level.current(), 0f)
    }

    // ---- on-device engine ----

    @Test
    fun `local engine without a recognizer asks for setup and records nothing`() = runRig(OtConfig(stt = SttConfig(engine = "local"))) { rig ->
        rig.onDevice.mode = OnDeviceMode.UNAVAILABLE
        tap(rig)
        assertEquals("Speech recognition unavailable", rig.toast?.title)
        assertEquals(ToastAction.OpenRoute(Routes.STT), rig.toast?.action)
        assertFalse("never the self-hosted server-address hint", rig.toast?.detail.orEmpty().contains("server address"))
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertEquals("the cloud preflight is skipped for the local engine", 0, rig.micFake.ensureCount)
    }

    @Test
    fun `local engine skips the cloud preflight and prewarm`() = runRig(OtConfig(stt = SttConfig(engine = "local"))) { rig ->
        rig.onDevice.mode = OnDeviceMode.FED
        rig.sttFake.preflightFailure = SttException(SttErrorCode.NOT_CONFIGURED, "would block a cloud user")
        dictate(rig)
        assertEquals(0, rig.sttFake.prewarmCount)
        assertTrue(rig.sttFake.transcribed.isEmpty())
        assertEquals("on device", rig.inserter.inserts.single().first)
        val e = rig.entries().single()
        assertEquals("local", e.provider)
    }

    @Test
    fun `LIVE engine finishing by itself ends the recording and delivers stopLive text`() = runRig(OtConfig(stt = SttConfig(engine = "local"))) { rig ->
        rig.onDevice.mode = OnDeviceMode.LIVE
        tap(rig)
        assertEquals(UiPhase.RECORDING, rig.state.phase)
        assertTrue("the recognizer owns the microphone: no AudioRecord", rig.captureFake.events.isEmpty())
        rig.onDevice.endLive()
        assertEquals(UiPhase.THINKING, rig.state.phase)
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertEquals("on device live", rig.inserter.inserts.single().first)
        assertEquals("local", rig.entries().single().provider)
        assertTrue(rig.captureFake.events.isEmpty())
    }

    @Test
    fun `a tap during LIVE stops it and the following EngineFinished is ignored`() = runRig(OtConfig(stt = SttConfig(engine = "local"))) { rig ->
        rig.onDevice.mode = OnDeviceMode.LIVE
        tap(rig)
        tap(rig)
        rig.onDevice.endLive()
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        assertEquals(1, rig.inserter.inserts.size)
        tap(rig)
        assertEquals("the stale callback did not leave a second dictation behind", UiPhase.RECORDING, rig.state.phase)
    }

    @Test
    fun `EngineFinished while thinking or idle does nothing`() = runRig { rig ->
        rig.dispatch(Input.EngineFinished)
        runCurrent()
        assertEquals(UiPhase.IDLE, rig.state.phase)
        rig.sttGate = CompletableDeferred()
        dictate(rig)
        rig.dispatch(Input.EngineFinished)
        runCurrent()
        assertEquals(UiPhase.THINKING, rig.state.phase)
    }

    @Test
    fun `LIVE failure shows the stt toast without a retry because no audio exists`() = runRig(OtConfig(stt = SttConfig(engine = "local"))) { rig ->
        rig.onDevice.mode = OnDeviceMode.LIVE
        tap(rig)
        rig.onDevice.failure = SttException(SttErrorCode.TIMEOUT, "recognizer error")
        tap(rig)
        assertEquals("Connection problem", rig.toast?.title)
        assertEquals(ToastKind.Error(false), rig.toast?.kind)
        assertNull(rig.controller.retryInfo.value)
        assertEquals(HistoryStatus.FAILED, rig.entries().single().status)
    }

    // ---- privacy of logs ----

    @Test
    fun `no log line contains the dictated text`() = runRig { rig ->
        rig.sttFake.result = Transcript("my secret sentence", null, "fake", "fake-model")
        dictate(rig)
        rig.sttFake.failure = SttException(SttErrorCode.OTHER, "x", "my secret sentence in detail")
        dictate(rig)
        assertTrue(log.messages().none { it.contains("secret sentence") })
    }
}
