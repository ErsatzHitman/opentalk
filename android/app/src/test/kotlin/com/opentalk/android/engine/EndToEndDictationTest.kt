package com.opentalk.android.engine

import com.opentalk.android.ime.KeyboardTarget
import com.opentalk.android.ime.RoutingTextInserter
import com.opentalk.android.ime.SpeechRequest
import com.opentalk.android.model.CapturedAudio
import com.opentalk.android.model.CopyReason
import com.opentalk.android.model.HistoryStatus
import com.opentalk.android.model.Input
import com.opentalk.android.model.InsertResult
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.SttConfig
import com.opentalk.android.model.UiPhase
import com.opentalk.android.net.OkHttpTransport
import com.opentalk.android.stt.DefaultSttService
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
import com.opentalk.android.testing.FakeTargetTracker
import com.opentalk.android.testing.FakeTextCore
import com.opentalk.android.testing.FakeTextInserter
import com.opentalk.android.testing.FakeTextPipeline
import com.opentalk.android.testing.FakeVadAnalyzer
import com.opentalk.android.util.SecretNames
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * One dictation through the real pieces after the microphone: controller -> real speech-to-text service (the custom
 * OpenAI-compatible provider over real HTTP, against a local server) -> real routing inserter -> the voice keyboard or
 * the app that asked for speech input. Only the hardware (microphone, sounds, vibration) is faked.
 */
class EndToEndDictationTest {
    private val log = FakeLog()
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Before
    fun setUp() {
        log.install()
        server.start()
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.close()
        log.uninstall()
    }

    private class Keyboard(private val active: Boolean) : KeyboardTarget {
        val commits = mutableListOf<String>()
        override fun isActive() = active
        override suspend fun commit(text: String): Boolean { commits += text; return true }
        override fun packageName() = "com.example.chat"
    }

    private fun controller(inserter: RoutingTextInserter, history: FakeHistoryStore): DefaultDictationController {
        val cfg = OtConfig(stt = SttConfig(provider = "custom", customBaseUrl = server.url("/v1").toString()))
        val capture = FakeAudioCapture().also { it.captured = CapturedAudio(PcmAudio(ShortArray(16_000) { 1_000 }), deviceLost = false) }
        return DefaultDictationController(
            scope = scope, config = FakeConfigRepository(cfg), secrets = FakeSecretStore(), history = history,
            stt = DefaultSttService(OkHttpTransport(), FakeSecretStore(mapOf(SecretNames.CUSTOM_STT to "test-key")), FakeTextCore()),
            llm = FakeLlmClient(), text = FakeTextPipeline(), capture = capture, vad = FakeVadAnalyzer(),
            cues = FakeCuePlayer(), haptics = FakeHaptics(), mediaFocus = FakeMediaFocus(), onDevice = FakeOnDeviceStt(),
            targets = FakeTargetTracker(null), inserter = inserter, clipboard = FakeClipboardWriter(),
            micForeground = FakeMicForeground(), clock = FakeClock(),
        )
    }

    private fun runDictation(c: DefaultDictationController) = runBlocking {
        suspend fun await(phase: UiPhase) = try {
            withTimeout(10_000) { while (c.state.value.phase != phase) delay(10) }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("never reached $phase: ${c.state.value}", e)
        }
        c.dispatch(Input.BubbleTap)
        await(UiPhase.RECORDING)
        c.dispatch(Input.BubbleTap)
        await(UiPhase.IDLE)
    }

    /** Requests the server saw for the transcription endpoint (the prewarm probe is answered but not recorded). */
    private val transcriptions = java.util.concurrent.CopyOnWriteArrayList<mockwebserver3.RecordedRequest>()

    private fun reply(text: String) {
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse =
                if (request.url.encodedPath.endsWith("/audio/transcriptions")) {
                    transcriptions += request
                    MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"text":"$text"}""").build()
                } else {
                    MockResponse.Builder().code(200).build() // the prewarm HEAD: no body, as a real server answers it
                }
        }
    }

    @Test
    fun theTranscriptIsTypedByTheVoiceKeyboard() {
        reply("Ship the release on Friday.")
        val keyboard = Keyboard(active = true)
        val history = FakeHistoryStore()
        runDictation(controller(RoutingTextInserter(keyboard, FakeTextInserter(), request = { null }), history))

        val sent = transcriptions.single()
        assertEquals("/v1/audio/transcriptions", sent.url.encodedPath)
        assertEquals("Bearer test-key", sent.headers["Authorization"])
        val entry = runBlocking { history.load(10) }.single()
        assertEquals(listOf("Ship the release on Friday. "), keyboard.commits)
        assertEquals(HistoryStatus.OK, entry.status)
        assertEquals("Ship the release on Friday.", entry.text)
    }

    @Test
    fun theTranscriptGoesBackToTheAppThatAskedForSpeech() {
        reply("Pizza places near me")
        val got = mutableListOf<String>()
        val request = SpeechRequest("com.example.search") { got += it }
        val keyboard = Keyboard(active = true)
        val fallback = FakeTextInserter(InsertResult.CopiedOnly(CopyReason.NO_TEXT_FIELD))
        runDictation(controller(RoutingTextInserter(keyboard, fallback, request = { request }), FakeHistoryStore()))

        assertEquals(listOf("Pizza places near me"), got)
        assertTrue("not typed anywhere else", keyboard.commits.isEmpty() && fallback.inserts.isEmpty())
    }
}
