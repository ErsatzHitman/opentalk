package com.opentalk.android.api

interface SecretStore {
    fun get(name: String): String?

    /** Trims; an empty value removes. */
    fun set(name: String, value: String)
    fun remove(name: String)
    fun has(name: String): Boolean

    /** "sk-...abcd", dots when <= 8 chars (desktop secrets::mask). */
    fun mask(value: String): String
}
