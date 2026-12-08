package com.opentalk.android.data

import com.opentalk.android.model.LlmProviderId
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.SttProviderId
import com.opentalk.android.model.toCoreJson
import com.opentalk.android.testing.Fixtures
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * What the Rust core accepts (`testdata/core_config_full.json` is the shared golden): every key has the golden's JSON
 * type, every enum-like string is one Rust parses, model-map keys are provider ids and no number is negative.
 */
internal fun assertContractValid(cfg: OtConfig) {
    val actual = Json.parseToJsonElement(cfg.toCoreJson()).jsonObject
    val golden = Json.parseToJsonElement(Fixtures.testdata("core_config_full.json")).jsonObject
    assertEquals("same top-level keys", golden.keys, actual.keys)
    assertSameShape("", golden, actual)

    fun str(path: String, obj: JsonObject, key: String) = obj.getValue(key).jsonPrimitive.content.also { assertTrue("$path$key", true) }
    assertTrue("theme", str("", actual, "theme") in setOf("auto", "light", "dark"))
    assertTrue("filler_mode", str("", actual, "filler_mode") in setOf("off", "standard", "aggressive"))
    assertTrue("activation_mode", str("", actual, "activation_mode") in setOf("tap", "hold"))
    val stt = actual.getValue("stt").jsonObject
    assertTrue("stt.engine", str("stt.", stt, "engine") in setOf("cloud", "local"))
    val sttIds = SttProviderId.entries.map { it.wire }.toSet()
    assertTrue("stt.provider", str("stt.", stt, "provider") in sttIds)
    assertTrue("stt.models keys", sttIds.containsAll(stt.getValue("models").jsonObject.keys))
    val ai = actual.getValue("ai_cleanup").jsonObject
    val llmIds = LlmProviderId.entries.map { it.wire }.toSet()
    assertTrue("ai_cleanup.provider", str("ai.", ai, "provider") in llmIds)
    assertTrue("ai_cleanup.models keys", llmIds.containsAll(ai.getValue("models").jsonObject.keys))
    assertTrue("ai_cleanup.rewrite_models keys", llmIds.containsAll(ai.getValue("rewrite_models").jsonObject.keys))
    assertNoNegativeNumbers("", actual)
    assertFalse("bubble must not leak", actual.containsKey("bubble"))
    assertFalse("mic_device_android must not leak", actual.containsKey("mic_device_android"))
    assertFalse("mic_device_android_key must not leak", actual.containsKey("mic_device_android_key"))
}

private fun assertSameShape(path: String, golden: JsonObject, actual: JsonObject) {
    for ((key, g) in golden) {
        val a = actual.getValue(key)
        assertEquals("$path$key has the wrong JSON type", kind(g), kind(a))
        if (g is JsonObject && a is JsonObject && key != "models" && key != "rewrite_models") assertSameShape("$path$key.", g, a)
    }
}

private fun kind(e: JsonElement): String = when (e) {
    is JsonObject -> "object"
    is JsonArray -> "array"
    is JsonPrimitive -> if (e.isString) "string" else if (e.content == "true" || e.content == "false") "bool" else "number"
}

private fun assertNoNegativeNumbers(path: String, obj: JsonObject) {
    for ((k, v) in obj) {
        when {
            v is JsonObject -> assertNoNegativeNumbers("$path$k.", v)
            v is JsonPrimitive && !v.isString && v.content.toDoubleOrNull() != null ->
                assertTrue("$path$k is negative", v.content.toDouble() >= 0)
        }
    }
}
