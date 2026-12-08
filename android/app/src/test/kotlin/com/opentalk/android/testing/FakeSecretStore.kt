package com.opentalk.android.testing

import com.opentalk.android.api.SecretStore

/** In-memory [SecretStore] with the real trim / empty-removes / mask semantics. */
class FakeSecretStore(initial: Map<String, String> = emptyMap()) : SecretStore {
    private val map = LinkedHashMap(initial)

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
