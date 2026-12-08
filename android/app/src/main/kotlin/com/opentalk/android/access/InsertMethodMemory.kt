package com.opentalk.android.access

import com.opentalk.android.model.InsertResult.Inserted.Method

/**
 * Per-package working insert method (PLAN 8.3 step 4): in memory only, LRU of [CAPACITY] packages, cleared when the
 * service reconnects. Thread safe.
 */
class InsertMethodMemory(private val capacity: Int = CAPACITY) {
    private val map = object : LinkedHashMap<String, Method>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Method>?): Boolean = size > capacity
    }

    /** Method order for [packageName]: the remembered method first, else the default `[SET_TEXT, PASTE]`. */
    fun preferred(packageName: String?): List<Method> {
        val remembered = packageName?.let { synchronized(map) { map[it] } }
        return if (remembered == Method.PASTE) PASTE_FIRST else DEFAULT
    }

    fun remember(packageName: String?, method: Method) {
        if (packageName == null) return
        synchronized(map) { map[packageName] = method }
    }

    fun clear() = synchronized(map) { map.clear() }

    val size: Int get() = synchronized(map) { map.size }

    companion object {
        const val CAPACITY = 64
        val DEFAULT: List<Method> = listOf(Method.SET_TEXT, Method.PASTE)
        val PASTE_FIRST: List<Method> = listOf(Method.PASTE, Method.SET_TEXT)
    }
}
