package com.opentalk.android

import com.opentalk.android.api.CaptureException
import com.opentalk.android.api.CaptureFailure
import com.opentalk.android.core.CoreJson
import com.opentalk.android.model.ANDROID_ONLY_KEYS
import com.opentalk.android.model.CapturedAudio
import com.opentalk.android.model.DictationUiState
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.HistoryStatus
import com.opentalk.android.model.LlmProviderId
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.PcmAudio
import com.opentalk.android.model.SttProviderId
import com.opentalk.android.model.UiPhase
import com.opentalk.android.model.VadStats
import com.opentalk.android.testing.FakeLog
import com.opentalk.android.testing.Fixtures
import com.opentalk.android.util.LogSink
import com.opentalk.android.util.OtLog
import com.opentalk.android.util.Routes
import com.opentalk.android.util.Sdk
import kotlinx.serialization.encodeToString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** AppGraph-free: constructs the frozen model classes and round-trips configs. */
class ScaffoldSmokeTest {
    private val json = CoreJson.json
    private var sinkBefore: LogSink = OtLog.sink

    @After
    fun restore() {
        OtLog.sink = sinkBefore
        Sdk.supplier = { android.os.Build.VERSION.SDK_INT }
    }

    @Test
    fun defaultConfigRoundTrips() {
        val cfg = OtConfig()
        val text = json.encodeToString(cfg)
        assertEquals(cfg, json.decodeFromString<OtConfig>(text))
        assertEquals(3, cfg.version)
        assertEquals("rewrite this concisely", cfg.rewriteTrigger)
    }

    @Test
    fun fullyPopulatedConfigRoundTripsAndKeepsAndroidOnlyKeys() {
        val cfg = Fixtures.fullyPopulatedConfig()
        val text = json.encodeToString(cfg)
        assertEquals(cfg, json.decodeFromString<OtConfig>(text))
        for (key in ANDROID_ONLY_KEYS) assertTrue("$key must be persisted", "\"$key\"" in text)
    }

    @Test
    fun partialAndUnknownKeysLoad() {
        val cfg = json.decodeFromString<OtConfig>("""{"theme":"dark","unknown_future_key":{"a":1},"stt":{"provider":"groq"}}""")
        assertEquals("dark", cfg.theme)
        assertEquals("groq", cfg.stt.provider)
        assertEquals("whisper-1", cfg.stt.customModel)
        assertNull(cfg.micDeviceAndroid)
    }

    @Test
    fun providerEnumsMatchTheDesktopWireValues() {
        assertEquals(
            listOf("openai", "groq", "xai", "mistral", "gemini", "deepgram", "assemblyai", "corti", "tinfoil", "openrouter", "custom"),
            SttProviderId.entries.map { it.wire },
        )
        assertEquals(
            listOf("openai", "anthropic", "gemini", "groq", "openrouter", "custom", "azure-openai", "bedrock", "vertex"),
            LlmProviderId.entries.map { it.wire },
        )
        assertEquals(SttProviderId.CUSTOM, SttProviderId.fromWire("custom"))
        assertNull(SttProviderId.fromWire("nope"))
        assertTrue(SttProviderId.CUSTOM.selfHosted)
    }

    @Test
    fun audioModelsBehave() {
        assertEquals(1_000L, PcmAudio(ShortArray(16_000)).durationMs)
        assertEquals(32_044, PcmAudio(ShortArray(16_000)).wavByteSize)
        assertTrue(PcmAudio(ShortArray(0)).isEmpty)
        assertTrue(VadStats(speechMs = 119, firstSpeechMs = 0, lastSpeechMs = 119).isSilent)
        assertTrue(VadStats(speechMs = 500, firstSpeechMs = null, lastSpeechMs = null).isSilent)
        assertFalse(VadStats(speechMs = 120, firstSpeechMs = 0, lastSpeechMs = 120).isSilent)
        assertFalse(CapturedAudio(PcmAudio(ShortArray(1)), deviceLost = false).deviceLost)
        assertEquals(CaptureFailure.TIMEOUT, CaptureException(CaptureFailure.TIMEOUT, "x").failure)
    }

    @Test
    fun historyEntryUsesDesktopKeyNames() {
        val text = json.encodeToString(HistoryEntry(id = 3, status = HistoryStatus.FAILED, appExe = "com.x", durationMs = 5))
        assertTrue(text, "\"status\":\"failed\"" in text && "\"app_exe\":\"com.x\"" in text && "\"duration_ms\":5" in text)
        assertEquals(HistoryStatus.DISCARDED, json.decodeFromString<HistoryEntry>("""{"status":"discarded"}""").status)
    }

    @Test
    fun uiStateDefaultsAreIdle() {
        val s = DictationUiState()
        assertEquals(UiPhase.IDLE, s.phase)
        assertNull(s.toast)
        assertFalse(s.micLive)
    }

    @Test
    fun routesAreFrozen() {
        assertEquals("home", Routes.HOME)
        assertEquals("snippet/4", Routes.snippet(4))
        assertEquals("history/77", Routes.historyEntry(77))
    }

    @Test
    fun otLogGoesThroughTheInstalledSink() {
        val log = FakeLog().install()
        OtLog.i("Tag", "hello")
        OtLog.e("Tag", "boom", IllegalStateException("x"))
        log.uninstall()
        assertEquals(listOf(4, 6), log.entries.map { it.level })
        assertNotNull(log.entries[1].t)
    }

    @Test
    fun sdkSeamIsOverridable() {
        Sdk.supplier = { 34 }
        assertEquals(34, Sdk.int)
    }
}
