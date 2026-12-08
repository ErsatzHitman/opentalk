package com.opentalk.android

import com.opentalk.android.core.CoreJson
import com.opentalk.android.model.ANDROID_ONLY_KEYS
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.toCoreJson
import com.opentalk.android.testing.Fixtures
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Kotlin half of the contract shared with Rust `tests/config_contract.rs` (PLAN 5.5). */
class CoreConfigContractTest {
    private val golden = Fixtures.testdata("core_config_full.json")

    private fun normalise(text: String): String = Json.parseToJsonElement(text).toString()

    @Test
    fun projectionOfTheFullyPopulatedConfigEqualsTheGoldenFixtureByteForByte() {
        val projected = Fixtures.fullyPopulatedConfig().toCoreJson()
        assertEquals("regenerate testdata/core_config_full.json together with Rust Config", normalise(golden), normalise(projected))
    }

    @Test
    fun noAndroidOnlyKeyLeaks() {
        val projected = Json.parseToJsonElement(Fixtures.fullyPopulatedConfig().toCoreJson()).jsonObject
        for (key in ANDROID_ONLY_KEYS) assertFalse("$key leaked into the core config", projected.containsKey(key))
        assertFalse(Json.parseToJsonElement(golden).jsonObject.keys.any { it in ANDROID_ONLY_KEYS })
        assertTrue(Json.parseToJsonElement(golden).jsonObject.containsKey("stt"))
    }

    @Test
    fun theProjectionDropsExactlyTheAndroidOnlyKeys() {
        val full = CoreJson.json.encodeToJsonElement(OtConfig.serializer(), Fixtures.fullyPopulatedConfig()) as JsonObject
        val projected = Json.parseToJsonElement(Fixtures.fullyPopulatedConfig().toCoreJson()).jsonObject
        assertEquals(ANDROID_ONLY_KEYS, full.keys - projected.keys)
        assertEquals(full.keys - ANDROID_ONLY_KEYS, projected.keys)
    }

    @Test
    fun theDefaultConfigProjectsToDesktopKeysOnly() {
        val keys = Json.parseToJsonElement(OtConfig().toCoreJson()).jsonObject.keys
        assertEquals(Json.parseToJsonElement(golden).jsonObject.keys, keys)
    }

    @Test
    fun theFixtureIsFullyPopulated() {
        // Guard against a field being added to OtConfig without being set to a non-default value in the fixture.
        val defaults = Json.parseToJsonElement(OtConfig().toCoreJson()).jsonObject
        val full = Json.parseToJsonElement(Fixtures.fullyPopulatedConfig().toCoreJson()).jsonObject
        for ((key, value) in full) {
            assertTrue("$key equals its default in Fixtures.fullyPopulatedConfig()", value != defaults[key])
        }
        val sttDefaults = defaults.getValue("stt").jsonObject
        for ((key, value) in full.getValue("stt").jsonObject) assertTrue("stt.$key is a default", value != sttDefaults[key])
        val aiDefaults = defaults.getValue("ai_cleanup").jsonObject
        for ((key, value) in full.getValue("ai_cleanup").jsonObject) assertTrue("ai_cleanup.$key is a default", value != aiDefaults[key])
    }
}
