package com.opentalk.android.data

import com.opentalk.android.api.Registries
import com.opentalk.android.core.CoreJson
import com.opentalk.android.model.AiCleanupConfig
import com.opentalk.android.model.BubblePrefs
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.SttConfig
import com.opentalk.android.model.normalized
import com.opentalk.android.model.toCoreJson
import com.opentalk.android.testing.Fixtures
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigMigrationTest {
    private val reg = Fixtures.registries()
    private val noReg = Registries(emptyList(), emptyList())

    private fun parse(text: String, registries: Registries = noReg) = ConfigMigration.parse(text, registries)!!

    @Test
    fun `defaults round trip unchanged`() {
        val text = CoreJson.json.encodeToString(OtConfig.serializer(), OtConfig())
        val r = parse(text)
        assertEquals(OtConfig(), r.config)
        assertFalse("nothing to rewrite", r.changed)
        assertTrue(r.droppedKeys.isEmpty())
    }

    @Test
    fun `the fully populated config round trips apart from the version migration`() {
        val full = Fixtures.fullyPopulatedConfig()
        val r = parse(CoreJson.json.encodeToString(OtConfig.serializer(), full), reg)
        assertEquals(full.copy(version = 3), r.config)
        assertTrue("version 2 was migrated", r.changed)
    }

    @Test
    fun `partial json loads with defaults`() {
        val r = parse("""{"theme":"dark","stt":{"provider":"groq"},"snippets":[{"trigger":"a","replacement":"b"}]}""")
        assertEquals("dark", r.config.theme)
        assertEquals("groq", r.config.stt.provider)
        assertEquals(SttConfig().timeoutMs, r.config.stt.timeoutMs)
        assertEquals(1, r.config.snippets.size)
        assertEquals(OtConfig().audioCues, r.config.audioCues)
    }

    @Test
    fun `unknown keys are ignored`() {
        val r = parse("""{"hotkey":"F8","future_key":{"a":1},"stt":{"surprise":true},"theme":"light"}""")
        assertEquals("light", r.config.theme)
        assertEquals(SttConfig(), r.config.stt)
    }

    @Test
    fun `version 1 migrates the rewrite settings and timeout`() {
        val r = parse(
            """{"version":1,"ai_cleanup":{"provider":"openrouter","models":{"openrouter":"x/old"},"azure_deployment":"dep","rewrite_timeout_ms":10000}}""",
        )
        assertEquals(3, r.config.version)
        assertEquals(mapOf("openrouter" to "x/old"), r.config.aiCleanup.rewriteModels)
        assertEquals("dep", r.config.aiCleanup.rewriteAzureDeployment)
        assertEquals(AiCleanupConfig().rewriteTimeoutMs, r.config.aiCleanup.rewriteTimeoutMs)
        assertTrue(r.changed)
    }

    @Test
    fun `version 1 keeps rewrite settings that already exist`() {
        val r = parse(
            """{"version":1,"ai_cleanup":{"models":{"openai":"a"},"rewrite_models":{"openai":"b"},"azure_deployment":"dep","rewrite_azure_deployment":"rw"}}""",
        )
        assertEquals(mapOf("openai" to "b"), r.config.aiCleanup.rewriteModels)
        assertEquals("rw", r.config.aiCleanup.rewriteAzureDeployment)
    }

    @Test
    fun `version 2 only resets the old 10 s rewrite timeout`() {
        assertEquals(30_000L, parse("""{"version":2,"ai_cleanup":{"rewrite_timeout_ms":10000}}""").config.aiCleanup.rewriteTimeoutMs)
        assertEquals(3_000L, parse("""{"version":2,"ai_cleanup":{"rewrite_timeout_ms":3000}}""").config.aiCleanup.rewriteTimeoutMs)
        assertEquals("v2 does not copy the cleanup models", emptyMap<String, String>(), parse("""{"version":2,"ai_cleanup":{"models":{"openai":"a"}}}""").config.aiCleanup.rewriteModels)
        val v3 = parse("""{"version":3,"ai_cleanup":{"rewrite_timeout_ms":10000}}""")
        assertEquals("an explicit 10000 in a v3 file is kept", 10_000L, v3.config.aiCleanup.rewriteTimeoutMs)
        assertFalse(v3.changed)
    }

    @Test
    fun `a version newer than the app is kept`() {
        assertEquals(7, parse("""{"version":7}""").config.version)
    }

    @Test
    fun `garbage enum strings are coerced to values rust accepts`() {
        val text = """{
            "theme":"neon","filler_mode":"max","activation_mode":"voice","history_retention_days":-5,
            "stt":{"engine":"cloudy","provider":"bogus","models":{"bogus":"x","openai":"m"},"timeout_ms":-1},
            "ai_cleanup":{"provider":"nope","models":{"nope":"a","anthropic":"b"},"rewrite_models":{"zzz":"c"},"timeout_ms":-9,"rewrite_timeout_ms":-9}
        }"""
        val c = parse(text).config
        assertEquals("auto", c.theme)
        assertEquals("standard", c.fillerMode)
        assertEquals("tap", c.activationMode)
        assertEquals(0, c.historyRetentionDays)
        assertEquals("cloud", c.stt.engine)
        assertEquals("openai", c.stt.provider)
        assertEquals(mapOf("openai" to "m"), c.stt.models)
        assertEquals(0L, c.stt.timeoutMs)
        assertEquals("openrouter", c.aiCleanup.provider)
        assertEquals(mapOf("anthropic" to "b"), c.aiCleanup.models)
        assertTrue(c.aiCleanup.rewriteModels.isEmpty())
        assertEquals(0L, c.aiCleanup.timeoutMs)
        assertEquals(0L, c.aiCleanup.rewriteTimeoutMs)
        assertContractValid(c)
    }

    @Test
    fun `garbage with the real registries is contract valid too`() {
        val c = parse("""{"stt":{"provider":"nonsense"},"ai_cleanup":{"provider":"bedrock-ish"},"theme":5}""", reg).config
        assertContractValid(c)
    }

    @Test
    fun `mistyped values drop only that key`() {
        val r = parse(
            """{"audio_cues":"yes","theme":"dark","stt":{"timeout_ms":"slow","provider":"groq","models":["x"]},"dictionary":"words","snippets":[1],"history_enabled":false}""",
        )
        val c = r.config
        assertEquals(OtConfig().audioCues, c.audioCues)
        assertEquals("dark", c.theme)
        assertEquals("groq", c.stt.provider)
        assertEquals(SttConfig().timeoutMs, c.stt.timeoutMs)
        assertTrue(c.stt.models.isEmpty())
        assertTrue(c.dictionary.isEmpty())
        assertTrue(c.snippets.isEmpty())
        assertFalse(c.historyEnabled)
        assertTrue(r.changed)
        assertEquals(setOf("audio_cues", "stt.timeout_ms", "stt.models", "dictionary", "snippets"), r.droppedKeys.toSet())
        assertContractValid(c)
    }

    @Test
    fun `a wrongly typed nested object is dropped whole`() {
        val c = parse("""{"stt":"cloud","ai_cleanup":5,"bubble":[],"theme":"dark"}""").config
        assertEquals(SttConfig(), c.stt)
        assertEquals(AiCleanupConfig(), c.aiCleanup)
        assertEquals(BubblePrefs(), c.bubble)
        assertEquals("dark", c.theme)
    }

    @Test
    fun `not a json object gives null`() {
        assertNull(ConfigMigration.parse("[1,2]", noReg))
        assertNull(ConfigMigration.parse("garbage", noReg))
        assertNull(ConfigMigration.parse("", noReg))
        assertNull(ConfigMigration.parse("42", noReg))
        assertNotNull(ConfigMigration.parse("{}", noReg))
    }

    @Test
    fun `a utf8 bom is tolerated`() {
        assertEquals("dark", parse("${Char(0xFEFF)}{\"theme\":\"dark\"}").config.theme)
    }

    @Test
    fun `android only keys survive the load but never reach rust`() {
        val c = parse("""{"mic_device_android":9,"bubble":{"enabled":true,"edge":"left","size_dp":48}}""").config
        assertEquals(9, c.micDeviceAndroid)
        assertTrue(c.bubble.enabled)
        assertEquals("left", c.bubble.edge)
        assertEquals(48, c.bubble.sizeDp)
        val projected = Json.parseToJsonElement(c.toCoreJson()).jsonObject
        assertFalse(projected.containsKey("bubble"))
        assertFalse(projected.containsKey("mic_device_android"))
    }

    @Test
    fun `bubble preferences are clamped`() {
        val c = parse("""{"bubble":{"size_dp":500,"opacity":0.1,"edge":"top","y_fraction":4.0}}""").config.bubble
        assertEquals(64, c.sizeDp)
        assertEquals(0.4f, c.opacity, 0f)
        assertEquals("right", c.edge)
        assertEquals(1f, c.yFraction, 0f)
        val low = parse("""{"bubble":{"size_dp":3,"opacity":7,"y_fraction":-1}}""").config.bubble
        assertEquals(32, low.sizeDp)
        assertEquals(1f, low.opacity, 0f)
        assertEquals(0f, low.yFraction, 0f)
    }

    @Test
    fun `finish applies migration normalization and clamps to an in memory config`() {
        val raw = OtConfig(version = 1, theme = "x", bubble = BubblePrefs(sizeDp = 1))
        val c = ConfigMigration.finish(raw, noReg)
        assertEquals(3, c.version)
        assertEquals("auto", c.theme)
        assertEquals(32, c.bubble.sizeDp)
        assertEquals("finish is idempotent", c, ConfigMigration.finish(c, noReg))
    }

    @Test
    fun `normalized with an empty registry falls back to the enums`() {
        val c = OtConfig(stt = SttConfig(provider = "assemblyai"), theme = "dark").normalized(noReg)
        assertEquals("assemblyai", c.stt.provider)
        assertEquals("dark", c.theme)
    }
}
