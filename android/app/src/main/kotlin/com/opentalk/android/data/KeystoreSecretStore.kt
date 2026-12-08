package com.opentalk.android.data

import com.opentalk.android.api.SecretStore
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.SecretKey

/** Source of the AES key (the Android Keystore in production, an in-memory key in tests). */
interface KeyProvider {
    fun key(): SecretKey
}

/** The Android Keystore backed key (Package 5). */
class AndroidKeystoreKeyProvider : KeyProvider {
    override fun key(): SecretKey = throw UnsupportedOperationException("Keystore key provider is not implemented yet")
}

/** `filesDir/secrets.json` encrypted with [KeyProvider] (Package 5). The P0 stub keeps secrets in memory only. */
@Suppress("unused") // P0 stub: the collaborators are used by Package 5
class KeystoreSecretStore(private val filesDir: File, private val keys: KeyProvider) : SecretStore {
    private val map = ConcurrentHashMap<String, String>()

    override fun get(name: String): String? = map[name]

    override fun set(name: String, value: String) {
        val v = value.trim()
        if (v.isEmpty()) map.remove(name) else map[name] = v
    }

    override fun remove(name: String) {
        map.remove(name)
    }

    override fun has(name: String): Boolean = map.containsKey(name)

    override fun mask(value: String): String {
        val v = value.trim()
        val n = v.codePointCount(0, v.length)
        if (n <= 8) return "\u2022".repeat(n)
        return v.take(3) + "..." + v.takeLast(4)
    }
}
