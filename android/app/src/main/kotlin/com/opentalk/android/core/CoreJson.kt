package com.opentalk.android.core

import kotlinx.serialization.json.Json

/** The shared JSON instance for config persistence and the JNI JSON contracts (DTOs are added by Package 1). */
object CoreJson {
    val json: Json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        explicitNulls = false
    }
}
