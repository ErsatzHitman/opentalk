package com.opentalk.android.data

import com.opentalk.android.testing.FakeLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class KeystoreSecretStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val log = FakeLog()
    private val keys = InMemoryKeyProvider()

    @Before
    fun setUp() {
        log.install()
    }

    @After
    fun tearDown() {
        log.uninstall()
    }

    private fun store() = KeystoreSecretStore(tmp.root, keys)
    private val file get() = File(tmp.root, "secrets.json")

    @Test
    fun `set get has remove`() {
        val s = store()
        assertNull(s.get("openai"))
        assertFalse(s.has("openai"))
        s.set("openai", "sk-abc")
        assertEquals("sk-abc", s.get("openai"))
        assertTrue(s.has("openai"))
        s.remove("openai")
        assertNull(s.get("openai"))
        assertFalse(s.has("openai"))
    }

    @Test
    fun `values are trimmed and an empty value removes`() {
        val s = store()
        s.set("groq", "  gsk-123 \n")
        assertEquals("gsk-123", s.get("groq"))
        s.set("groq", "   ")
        assertFalse(s.has("groq"))
        assertEquals("{}", file.readText())
    }

    @Test
    fun `values survive a restart and the file holds no plain text`() {
        store().apply {
            set("openai", "sk-plain-value-123")
            set("anthropic", "ak-other-456")
        }
        val text = file.readText()
        assertFalse(text.contains("sk-plain-value-123"))
        assertFalse(text.contains("ak-other-456"))
        assertTrue(text.contains("\"openai\""))
        val again = store()
        assertEquals("sk-plain-value-123", again.get("openai"))
        assertEquals("ak-other-456", again.get("anthropic"))
    }

    @Test
    fun `a sealed value moved to another name does not decrypt`() {
        store().apply {
            set("openai", "sk-1")
            set("groq", "gsk-2")
        }
        val swapped = file.readText().let { json ->
            val o = kotlinx.serialization.json.Json.parseToJsonElement(json) as kotlinx.serialization.json.JsonObject
            kotlinx.serialization.json.JsonObject(mapOf("openai" to o["groq"]!!, "groq" to o["openai"]!!)).toString()
        }
        file.writeText(swapped)
        val s = store()
        assertNull(s.get("openai"))
        assertNull(s.get("groq"))
    }

    @Test
    fun `an entry that cannot be decrypted is missing but preserved until it is set again`() {
        store().apply {
            set("openai", "sk-1")
            set("groq", "gsk-2")
        }
        val other = KeystoreSecretStore(tmp.root, InMemoryKeyProvider()) // a different key: nothing decrypts
        assertNull(other.get("openai"))
        assertFalse(other.has("groq"))
        other.set("xai", "xk-3")
        assertEquals("xk-3", other.get("xai"))
        val json = file.readText()
        assertTrue("undecryptable entries are kept", json.contains("\"openai\"") && json.contains("\"groq\""))
        assertTrue(log.messages().none { it.contains("sk-1") || it.contains("gsk-2") })
    }

    @Test
    fun `a corrupt file is moved aside and the store starts empty`() {
        file.writeText("{ not json")
        val s = store()
        assertNull(s.get("openai"))
        assertTrue(File(tmp.root, "secrets.json.bad").isFile)
        s.set("openai", "sk-new")
        assertEquals("sk-new", store().get("openai"))
    }

    @Test
    fun `an unreadable file is retried and never overwritten by a set`() {
        store().apply { set("openai", "sk-1"); set("groq", "gsk-2") }
        val original = file.readText()
        var failReads = true
        val failing = KeystoreSecretStore(tmp.root, keys, readText = { f -> if (failReads) throw java.io.IOException("transient") else f.readText() })
        assertNull(failing.get("openai"))
        assertFalse(failing.has("groq"))
        try {
            failing.set("anthropic", "ak-3")
            org.junit.Assert.fail("set must refuse while the file is unreadable")
        } catch (e: java.io.IOException) {
            // expected
        }
        try {
            failing.remove("openai")
            org.junit.Assert.fail("remove must refuse while the file is unreadable")
        } catch (e: java.io.IOException) {
            // expected
        }
        assertEquals("the file is untouched", original, file.readText())
        failReads = false
        assertEquals("the next call retries the load", "sk-1", failing.get("openai"))
        assertEquals("gsk-2", failing.get("groq"))
        failing.set("anthropic", "ak-3")
        assertEquals("gsk-2", store().get("groq"))
        assertEquals("ak-3", store().get("anthropic"))
    }

    @Test
    fun `writes are atomic and leave no temp file`() {
        val s = store()
        s.set("openai", "sk-1")
        s.set("openai", "sk-2")
        assertFalse(File(tmp.root, "secrets.json.tmp").exists())
        assertEquals("sk-2", store().get("openai"))
    }

    @Test
    fun `mask follows the desktop`() {
        val s = store()
        assertEquals("sk-...abcd", s.mask("sk-1234567890abcd"))
        assertEquals("sk-...abcd", s.mask("  sk-1234567890abcd \n"))
        assertEquals("•••••", s.mask("short"))
        assertEquals("•".repeat(8), s.mask("12345678"))
        assertEquals("short keys reveal two characters", "•••...89", s.mask("123456789"))
        assertEquals("•••...cd", s.mask("1234567890ab".replace("ab", "cd")))
        assertEquals("", s.mask(""))
        assertEquals("multi-byte characters are not split", "ééé...éééé", s.mask("é".repeat(13)))
        assertEquals("astral code points count once", "😀😀😀...😀😀😀😀", s.mask("😀".repeat(13)))
        assertEquals("short keys: the last two code points only", "•••...😀😀", s.mask("😀".repeat(11)))
        assertEquals("12 is still short", "•••...cd", s.mask("1234567890cd"))
        assertEquals("13 is the desktop shape", "123...abcd", s.mask("123456789abcd"))
    }

    @Test
    fun `no secret value reaches the log`() {
        val s = store()
        s.set("openai", "sk-very-secret-value")
        file.writeText("garbage")
        store().get("openai")
        assertTrue(log.entries.none { it.msg.contains("very-secret") })
    }
}
