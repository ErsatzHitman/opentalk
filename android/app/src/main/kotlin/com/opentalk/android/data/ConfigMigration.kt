package com.opentalk.android.data

import com.opentalk.android.api.Registries
import com.opentalk.android.core.CoreJson
import com.opentalk.android.model.AiCleanupConfig
import com.opentalk.android.model.BubblePrefs
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.SttConfig
import com.opentalk.android.model.normalized
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Turns whatever is in `config.json` into an [OtConfig] that is safe to use: lenient decoding (a mistyped key is
 * dropped, never fatal), the v1/v2 to v3 migration of desktop `Config::migrate`, then [normalized] (garbage enum
 * strings coerced to values Rust accepts) and the Android-only clamps. A hand-edited file can therefore never make a
 * core call fail.
 */
object ConfigMigration {
    const val CURRENT_VERSION = 3

    /** Result of [parse]: [changed] says the in-memory config differs from what the file said (rewrite it). */
    class Result(val config: OtConfig, val changed: Boolean, val droppedKeys: List<String>)

    private val nested: Map<String, KSerializer<*>> = mapOf(
        "stt" to SttConfig.serializer(),
        "ai_cleanup" to AiCleanupConfig.serializer(),
        "bubble" to BubblePrefs.serializer(),
    )

    /** Parses the text of `config.json`; null when it is not a JSON object at all (the caller falls back to defaults). */
    fun parse(text: String, reg: Registries): Result? {
        val root = try {
            CoreJson.json.parseToJsonElement(text.removePrefix(Char(0xFEFF).toString())) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return null
        val dropped = mutableListOf<String>()
        val pruned = prune(root, OtConfig.serializer(), "", dropped)
        val decoded = try {
            CoreJson.json.decodeFromJsonElement(OtConfig.serializer(), pruned)
        } catch (_: Exception) {
            dropped += "<all>"
            OtConfig()
        }
        val config = finish(decoded, reg)
        val changed = dropped.isNotEmpty() || decoded.version < CURRENT_VERSION || config != decoded ||
            root["version"] == null
        return Result(config, changed, dropped)
    }

    /** Migration, normalization and clamps for a config built in memory (also used by the repository on update). */
    fun finish(cfg: OtConfig, reg: Registries): OtConfig = clampBubble(migrate(cfg).normalized(reg))

    /** Port of desktop `Config::migrate` (versions before 3). */
    fun migrate(cfg: OtConfig): OtConfig {
        var ai = cfg.aiCleanup
        if (cfg.version < 2) {
            // Before v2 the rewrite used the cleanup model: carry those choices over so an upgrade changes nothing.
            if (ai.rewriteModels.isEmpty()) ai = ai.copy(rewriteModels = ai.models)
            if (ai.rewriteAzureDeployment.isEmpty()) ai = ai.copy(rewriteAzureDeployment = ai.azureDeployment)
        }
        if (cfg.version < 3) {
            // The first rewrite build saved an explicit 10 s timeout that timed out slow models: follow the default.
            if (ai.rewriteTimeoutMs == 10_000L) ai = ai.copy(rewriteTimeoutMs = AiCleanupConfig().rewriteTimeoutMs)
        }
        return cfg.copy(version = maxOf(cfg.version, CURRENT_VERSION), aiCleanup = ai)
    }

    private fun clampBubble(cfg: OtConfig): OtConfig {
        val b = cfg.bubble
        val opacity = if (b.opacity.isNaN()) 1.0f else b.opacity.coerceIn(0.4f, 1.0f)
        val y = if (b.yFraction.isNaN()) BubblePrefs().yFraction else b.yFraction.coerceIn(0f, 1f)
        val fixed = b.copy(
            sizeDp = b.sizeDp.coerceIn(32, 64),
            opacity = opacity,
            edge = if (b.edge == "left" || b.edge == "right") b.edge else "right",
            yFraction = y,
        )
        return if (fixed == b) cfg else cfg.copy(bubble = fixed)
    }

    /**
     * Drops every key of [obj] whose value does not decode on its own, recursing into the nested config objects so
     * one bad inner key does not cost the whole object.
     */
    private fun prune(obj: JsonObject, serializer: KSerializer<*>, path: String, dropped: MutableList<String>): JsonObject {
        val out = LinkedHashMap<String, JsonElement>()
        for ((key, value) in obj) {
            if (decodes(serializer, JsonObject(mapOf(key to value)))) {
                out[key] = value
                continue
            }
            val inner = nested[key]
            if (path.isEmpty() && inner != null && value is JsonObject) {
                out[key] = prune(value, inner, "$key.", dropped)
            } else {
                dropped += path + key
            }
        }
        return JsonObject(out)
    }

    private fun decodes(serializer: KSerializer<*>, element: JsonElement): Boolean = try {
        CoreJson.json.decodeFromJsonElement(serializer, element)
        true
    } catch (_: Exception) {
        false
    }
}
