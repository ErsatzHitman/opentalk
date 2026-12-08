package com.opentalk.android.llm.providers

import com.opentalk.android.model.LlmError
import com.opentalk.android.model.LlmException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.fail

internal fun json(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject

/** Asserts the built body equals [expected] (object key order does not matter). */
internal fun assertBody(expected: String, actual: JsonElement) = assertEquals(Json.parseToJsonElement(expected), actual)

internal fun call(
    model: String,
    base: String = "https://api.example.com/v1",
    key: String = "sk-test-key-12345",
    system: String = "SYS",
    user: String = "USR",
    maxTokens: Int = 300,
    openRouter: Boolean = false,
) = LlmCall(base, model, key, system, user, maxTokens, 4_000, openRouter)

internal inline fun llmError(block: () -> Unit): LlmError {
    try {
        block()
    } catch (e: LlmException) {
        return e.error
    }
    fail("expected an LlmException")
    throw IllegalStateException()
}
