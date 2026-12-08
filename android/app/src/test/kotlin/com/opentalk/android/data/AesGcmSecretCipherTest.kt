package com.opentalk.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** An in-memory AES-256 key, the JVM stand-in for the Android Keystore key. */
class InMemoryKeyProvider(private val key: SecretKey = newKey()) : KeyProvider {
    override fun key(): SecretKey = key

    companion object {
        fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }
}

class AesGcmSecretCipherTest {
    private val cipher = AesGcmSecretCipher(InMemoryKeyProvider())

    @Test
    fun `round trip`() {
        for (value in listOf("sk-1234567890abcd", "k", "unicode é中😀 key", "x".repeat(5000))) {
            assertEquals(value, cipher.decrypt("openai", cipher.encrypt("openai", value)))
        }
    }

    @Test
    fun `sealed form is base64 iv plus ciphertext and tag and never repeats`() {
        val a = cipher.encrypt("openai", "same")
        val b = cipher.encrypt("openai", "same")
        assertNotEquals("a fresh random IV per encryption", a, b)
        val raw = Base64.getDecoder().decode(a)
        assertEquals(12 + "same".length + 16, raw.size)
        assertTrue(!a.contains("same"))
    }

    @Test
    fun `a different secret name fails the AAD check`() {
        val sealed = cipher.encrypt("openai", "sk-secret")
        assertThrows(GeneralSecurityException::class.java) { cipher.decrypt("groq", sealed) }
    }

    @Test
    fun `a different key fails`() {
        val sealed = cipher.encrypt("openai", "sk-secret")
        assertThrows(GeneralSecurityException::class.java) { AesGcmSecretCipher(InMemoryKeyProvider()).decrypt("openai", sealed) }
    }

    @Test
    fun `tampering fails`() {
        val raw = Base64.getDecoder().decode(cipher.encrypt("openai", "sk-secret"))
        raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 1).toByte()
        assertThrows(GeneralSecurityException::class.java) { cipher.decrypt("openai", Base64.getEncoder().encodeToString(raw)) }
    }

    @Test
    fun `garbage input fails with a security exception`() {
        assertThrows(GeneralSecurityException::class.java) { cipher.decrypt("openai", "not base64 !!!") }
        assertThrows(GeneralSecurityException::class.java) { cipher.decrypt("openai", Base64.getEncoder().encodeToString(ByteArray(5))) }
        assertThrows(GeneralSecurityException::class.java) { cipher.decrypt("openai", "") }
    }
}
