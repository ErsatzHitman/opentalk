package com.opentalk.android.data

import com.opentalk.android.api.CoreException
import com.opentalk.android.core.CoreJson
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.Snippet
import com.opentalk.android.testing.FakeLog
import com.opentalk.android.testing.FakeTextCore
import com.opentalk.android.testing.Fixtures
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class FileConfigRepositoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val log = FakeLog()
    private val core = FakeTextCore()
    private val file get() = File(tmp.root, "config.json")
    private fun repo() = FileConfigRepository(tmp.root, core)

    @Before
    fun setUp() {
        log.install()
    }

    @After
    fun tearDown() {
        log.uninstall()
    }

    @Test
    fun `a missing file gives the defaults`() {
        val r = repo()
        assertEquals(OtConfig(), r.snapshot())
        assertEquals(OtConfig(), r.config.value)
        assertFalse("nothing is written until the first change", file.exists())
    }

    @Test
    fun `update persists and a new instance reads it back`() = runBlocking {
        val r = repo()
        r.update { it.copy(theme = "dark", dictionary = listOf("OpenTalk"), snippets = listOf(Snippet("a", "b"))) }
        assertEquals("dark", r.snapshot().theme)
        assertTrue(file.isFile)
        assertFalse("no temp file is left behind", File(tmp.root, "config.json.tmp").exists())
        val again = repo().snapshot()
        assertEquals("dark", again.theme)
        assertEquals(listOf("OpenTalk"), again.dictionary)
        assertEquals(listOf(Snippet("a", "b")), again.snippets)
    }

    @Test
    fun `the fully populated config round trips through the file`() = runBlocking {
        val full = Fixtures.fullyPopulatedConfig()
        repo().update { full }
        assertEquals(full.copy(version = 3), repo().snapshot())
    }

    @Test
    fun `the file uses the desktop key names plus the android only keys`() = runBlocking {
        repo().update { it.copy(micDeviceAndroid = 4, historyEnabled = false) }
        val json = Json.parseToJsonElement(file.readText()).jsonObject
        assertEquals("4", json.getValue("mic_device_android").toString())
        assertEquals("false", json.getValue("history_enabled").toString())
        assertTrue(json.containsKey("bubble"))
        assertTrue(json.containsKey("audio_cues"))
    }

    @Test
    fun `the flow emits each new value`() = runBlocking {
        val r = repo()
        r.update { it.copy(language = "fr") }
        assertEquals("fr", r.config.first().language)
        r.update { it.copy(language = "de") }
        assertEquals("de", r.config.value.language)
    }

    @Test
    fun `update normalizes what the ui hands it`() = runBlocking {
        val r = repo()
        r.update { it.copy(theme = "neon", fillerMode = "max") }
        assertEquals("auto", r.snapshot().theme)
        assertEquals("standard", r.snapshot().fillerMode)
        assertEquals("auto", repo().snapshot().theme)
    }

    @Test
    fun `a hand edited file with garbage enums loads as a contract valid config`() {
        file.writeText(
            """{"version":1,"theme":"neon","filler_mode":42,"activation_mode":"voice","audio_cues":"maybe",
               "stt":{"engine":"quantum","provider":"bogus","models":{"bogus":"x"},"timeout_ms":-3},
               "ai_cleanup":{"provider":"???","rewrite_timeout_ms":10000},"history_retention_days":-1,"surprise":[1,2,3]}""",
        )
        val c = repo().snapshot()
        assertEquals("auto", c.theme)
        assertEquals("standard", c.fillerMode)
        assertEquals(OtConfig().audioCues, c.audioCues)
        assertEquals("cloud", c.stt.engine)
        assertEquals("openai", c.stt.provider)
        assertContractValid(c)
        // the repaired config was written back, so the next start does not repair it again
        val onDisk = CoreJson.json.decodeFromString(OtConfig.serializer(), file.readText())
        assertEquals(c, onDisk)
        assertEquals(c, repo().snapshot())
    }

    @Test
    fun `a file that is not json is moved aside and defaults are used`() {
        file.writeText("this is not json {{{")
        val r = repo()
        assertEquals(OtConfig(), r.snapshot())
        assertTrue(File(tmp.root, "config.json.bad").isFile)
        assertEquals("this is not json {{{", File(tmp.root, "config.json.bad").readText())
        assertFalse(file.exists())
    }

    @Test
    fun `an interrupted write leaves the previous config intact`() = runBlocking {
        repo().update { it.copy(theme = "dark") }
        File(tmp.root, "config.json.tmp").writeText("{\"theme\":\"light\",\"trunc") // crash after creating the temp file
        assertEquals("dark", repo().snapshot().theme)
        repo().update { it.copy(language = "fr") }
        assertFalse(File(tmp.root, "config.json.tmp").exists())
        assertEquals("fr", repo().snapshot().language)
    }

    @Test
    fun `a complete temp file from the very first save is recovered`() {
        File(tmp.root, "config.json.tmp").writeText("""{"version":3,"theme":"dark"}""")
        assertEquals("dark", repo().snapshot().theme)
        assertTrue(file.isFile)
    }

    @Test
    fun `the file is never observed half written`() = runBlocking {
        val r = repo()
        r.update { it.copy(theme = "dark") }
        val stop = AtomicBoolean(false)
        val reads = AtomicInteger()
        val bad = AtomicInteger()
        val reader = thread {
            while (!stop.get()) {
                val text = try {
                    String(Files.readAllBytes(file.toPath()), Charsets.UTF_8)
                } catch (_: java.io.IOException) {
                    continue // briefly absent or locked on Windows while the rename happens
                }
                reads.incrementAndGet()
                val ok = try {
                    Json.parseToJsonElement(text).jsonObject.containsKey("theme")
                } catch (_: Exception) {
                    false
                }
                if (!ok) bad.incrementAndGet()
            }
        }
        repeat(150) { i -> r.update { it.copy(dictionary = List(i % 40 + 1) { n -> "word$n" }) } }
        stop.set(true)
        reader.join()
        assertTrue(reads.get() > 0)
        assertEquals("a reader saw a truncated config", 0, bad.get())
    }

    @Test
    fun `concurrent updates lose nothing and snapshots stay consistent`() = runBlocking {
        val r = repo()
        val stop = AtomicBoolean(false)
        val inconsistent = AtomicInteger()
        val reader = thread {
            while (!stop.get()) {
                val c = r.snapshot()
                // both fields are always written together by one transform: seeing them apart would be a torn read
                if (c.historyRetentionDays != c.dictionary.size) inconsistent.incrementAndGet()
            }
        }
        (1..100).map {
            async(Dispatchers.Default) {
                r.update { c -> c.copy(historyRetentionDays = c.historyRetentionDays + 1, dictionary = c.dictionary + "w") }
            }
        }.awaitAll()
        stop.set(true)
        reader.join()
        assertEquals(0, inconsistent.get())
        assertEquals("every update saw the latest value", 100, r.snapshot().historyRetentionDays)
        assertEquals(100, r.snapshot().dictionary.size)
        assertEquals(100, repo().snapshot().historyRetentionDays)
    }

    @Test
    fun `a transform that changes nothing does not rewrite the file`() = runBlocking {
        val r = repo()
        r.update { it.copy(theme = "dark") }
        val before = file.readBytes()
        val stamp = file.lastModified()
        Thread.sleep(20)
        r.update { it }
        assertEquals(stamp, file.lastModified())
        assertEquals(before.toList(), file.readBytes().toList())
    }

    @Test
    fun `the registries of the core drive provider validation`() {
        file.writeText("""{"stt":{"provider":"mistral"}}""")
        // the fixture registry has no mistral, so a registry aware repository coerces it
        assertEquals("openai", repo().snapshot().stt.provider)
    }

    @Test
    fun `an unavailable core falls back to the enum provider ids`() {
        core.failWith = CoreException("library missing")
        file.writeText("""{"stt":{"provider":"mistral"},"theme":"dark"}""")
        val c = repo().snapshot()
        assertEquals("mistral", c.stt.provider)
        assertEquals("dark", c.theme)
        assertNotNull(c)
    }

    @Test
    fun `no config content reaches the log`() {
        file.writeText("""{"dictionary":["secret-word"],"stt":{"provider":"bogus"},"snippets":"oops"}""")
        repo()
        assertTrue(log.entries.none { it.msg.contains("secret-word") })
    }
}
