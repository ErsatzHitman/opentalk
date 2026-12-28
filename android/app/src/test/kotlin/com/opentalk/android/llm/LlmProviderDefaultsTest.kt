package com.opentalk.android.llm

import com.opentalk.android.api.LlmModelInfo
import com.opentalk.android.api.LlmProviderInfo
import com.opentalk.android.api.Registries
import com.opentalk.android.model.LlmProviderId
import com.opentalk.android.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LlmProviderDefaultsTest {
    /** Drift guard: the built-in table must equal `rust/shared/llm/registry.rs` (the source of truth). */
    @Test
    fun builtInTableMatchesTheDesktopRegistry() {
        val src = File(Fixtures.androidDir(), "rust/shared/llm/registry.rs").readText()
        val rows = Regex("""LlmProviderInfo \{ id: LlmProviderId::(\w+), name: "[^"]*", base_url: "([^"]*)", key_url: "[^"]*", secret: "([^"]*)", models: &\[([^\]]*)\], enterprise: (true|false) \}""")
            .findAll(src).toList()
        assertEquals("every provider row is parsed", LlmProviderId.entries.size, rows.size)
        for (m in rows) {
            val (idName, base, secret, models, enterprise) = m.destructured
            val wire = idName.replace(Regex("([a-z])([A-Z])"), "$1-$2").lowercase()
            val id = LlmProviderId.fromWire(wire) ?: error("unknown provider $idName")
            val first = Regex("\"([^\"]*)\"").find(models)?.groupValues?.get(1).orEmpty()
            assertEquals(
                id.name,
                LlmProviderDefaults(base, secret, first, enterprise == "true"),
                LlmProviderDefaults.BUILT_IN.getValue(id),
            )
        }
    }

    @Test
    fun everyProviderHasABuiltInEntry() {
        assertEquals(LlmProviderId.entries.toSet(), LlmProviderDefaults.BUILT_IN.keys)
    }

    @Test
    fun resolvePrefersTheRegistryAndKeepsTheBuiltInSecretWhenBlank() {
        val reg = Registries(
            emptyList(),
            listOf(LlmProviderInfo("openai", "OpenAI", "https://x/v1", "", "", false, listOf(LlmModelInfo("a", "a")), "a")),
        )
        val d = LlmProviderDefaults.resolve(LlmProviderId.OPENAI, reg)
        assertEquals(LlmProviderDefaults("https://x/v1", "openai", "a", false), d)
        // not in the registry: built-in
        assertEquals(LlmProviderDefaults.BUILT_IN.getValue(LlmProviderId.GROQ), LlmProviderDefaults.resolve(LlmProviderId.GROQ, reg))
        assertEquals(LlmProviderDefaults.BUILT_IN.getValue(LlmProviderId.GROQ), LlmProviderDefaults.resolve(LlmProviderId.GROQ, null))
        assertTrue(LlmProviderDefaults.resolve(LlmProviderId.AZURE_OPENAI, null).enterprise)
    }

    @Test
    fun theTestFixtureRegistryAgreesWithTheTable() {
        for (info in Fixtures.registries().llm) {
            val id = LlmProviderId.fromWire(info.id)!!
            val b = LlmProviderDefaults.BUILT_IN.getValue(id)
            assertEquals(info.id, b.baseUrl, info.baseUrl)
            assertEquals(info.id, b.secretName, info.secretName)
        }
    }
}
