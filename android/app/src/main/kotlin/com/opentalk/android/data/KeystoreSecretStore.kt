package com.opentalk.android.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.opentalk.android.api.SecretStore
import com.opentalk.android.util.OtLog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.io.IOException
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Source of the AES key (the Android Keystore in production, an in-memory key in tests). */
interface KeyProvider {
    fun key(): SecretKey
}

/**
 * The Android Keystore backed AES-256 key (PLAN D7). The key never leaves the secure hardware / TEE where the device
 * has one; it is created on first use and reused for the lifetime of the install.
 */
class AndroidKeystoreKeyProvider(private val alias: String = DEFAULT_ALIAS) : KeyProvider {
    @Volatile
    private var cached: SecretKey? = null

    override fun key(): SecretKey {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
            val existing = store.getKey(alias, null) as? SecretKey
            val key = existing ?: generate()
            cached = key
            return key
        }
    }

    private fun generate(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        gen.init(spec)
        return gen.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val DEFAULT_ALIAS = "opentalk_secrets_v1"
    }
}

/**
 * `filesDir/secrets.json`: `{name: base64(iv||ct)}` encrypted with [AesGcmSecretCipher] (AAD = secret name), same
 * secret names as the desktop (`SecretNames`). Values are decrypted once on first use and cached in memory; writes
 * are atomic (temp file + rename). An entry that cannot be decrypted (the Keystore key was invalidated, the file was
 * edited) is reported as missing and left untouched in the file until it is set or removed by name. Nothing here is
 * ever logged except the secret NAME.
 */
class KeystoreSecretStore(
    filesDir: File,
    keys: KeyProvider,
    private val readText: (File) -> String = { it.readText(Charsets.UTF_8) }, // seam for I/O failure tests
) : SecretStore {
    private val file = File(filesDir, FILE_NAME)
    private val tmp = File(filesDir, "$FILE_NAME.tmp")
    private val cipher = AesGcmSecretCipher(keys)
    private val lock = Any()

    /** name -> sealed form, exactly as persisted (includes entries this process cannot decrypt). */
    private val sealed = LinkedHashMap<String, String>()

    /** name -> plaintext of every entry that decrypted. */
    private val plain = HashMap<String, String>()
    private var loaded = false

    override fun get(name: String): String? = synchronized(lock) {
        ensureLoaded()
        plain[name]
    }

    /** Writes must never run on a store whose file could not be read: persisting would wipe every other key. */
    private fun requireLoaded() {
        if (!ensureLoaded()) throw IOException("secrets file could not be read; not writing")
    }

    override fun set(name: String, value: String) {
        val v = value.trim()
        synchronized(lock) {
            requireLoaded()
            if (v.isEmpty()) {
                removeLocked(name)
                return
            }
            sealed[name] = cipher.encrypt(name, v)
            plain[name] = v
            persist()
        }
    }

    override fun remove(name: String) {
        synchronized(lock) {
            requireLoaded()
            removeLocked(name)
        }
    }

    override fun has(name: String): Boolean = synchronized(lock) {
        ensureLoaded()
        plain.containsKey(name)
    }

    /**
     * "sk-...abcd", dots when 8 characters or fewer (desktop `secrets::mask`, counted in code points). Short keys
     * (9 to 12) reveal only the last two characters, since the masked text ends up in UI state and screenshots.
     */
    override fun mask(value: String): String {
        val v = value.trim()
        val points = v.codePoints().toArray()
        val n = points.size
        if (n <= 8) return "•".repeat(n)
        if (n <= 12) return "•••...${String(points, n - 2, 2)}"
        val head = String(points, 0, 3)
        val tail = String(points, n - 4, 4)
        return "$head...$tail"
    }

    private fun removeLocked(name: String) {
        val had = sealed.remove(name) != null
        plain.remove(name)
        if (had) persist()
    }

    /** True once the file was read (or is absent or was moved aside); an I/O failure leaves it false so the next call retries. */
    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        val text = try {
            if (file.isFile) readText(file) else {
                loaded = true
                return true
            }
        } catch (e: IOException) {
            OtLog.w(TAG, "secrets file unreadable: ${e.javaClass.simpleName}")
            return false
        }
        loaded = true
        val obj = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (e: Exception) {
            null
        }
        if (obj == null) {
            // Keep the unreadable file for inspection instead of overwriting it with the next set().
            OtLog.e(TAG, "secrets file is corrupt; moved aside")
            runCatching { AtomicFiles.move(file, File(file.parentFile, "$FILE_NAME.bad")) }
            return true
        }
        for ((name, element) in obj) {
            val blob = (element as? JsonPrimitive)?.contentOrNull ?: continue
            sealed[name] = blob
            try {
                plain[name] = cipher.decrypt(name, blob)
            } catch (e: Exception) {
                OtLog.w(TAG, "secret '$name' cannot be decrypted (${e.javaClass.simpleName}); treated as missing")
            }
        }
        return true
    }

    private fun persist() {
        val json = JsonObject(sealed.mapValues { JsonPrimitive(it.value) }).toString()
        try {
            AtomicFiles.write(file, tmp, json.toByteArray(Charsets.UTF_8))
        } catch (e: IOException) {
            OtLog.e(TAG, "could not write secrets file: ${e.javaClass.simpleName}")
            throw e
        }
    }

    private companion object {
        const val FILE_NAME = "secrets.json"
        const val TAG = "SecretStore"
    }
}
