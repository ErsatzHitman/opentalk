package com.opentalk.android.data

import com.opentalk.android.api.ConfigRepository
import com.opentalk.android.api.Registries
import com.opentalk.android.api.TextCore
import com.opentalk.android.core.CoreJson
import com.opentalk.android.model.OtConfig
import com.opentalk.android.util.OtLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

/**
 * `filesDir/config.json` with desktop key names plus the Android-only keys (PLAN D6).
 *
 * - Loading is forgiving ([ConfigMigration]): a missing file gives defaults, a mistyped key is dropped, a file that is
 *   not JSON at all is moved aside to `config.json.bad` (like the desktop) and defaults are used.
 * - [update] is serialised by a mutex, so concurrent updates never lose a write and every one of them transforms the
 *   latest value; [snapshot] reads the published value and is therefore always one complete config.
 * - Writes are atomic (`config.json.tmp` fsynced, then renamed over the target). A failed write is logged and the
 *   new value is still published for this session instead of crashing the caller.
 */
class FileConfigRepository(filesDir: File, private val core: TextCore) : ConfigRepository {
    private val file = File(filesDir, FILE_NAME)
    private val tmp = File(filesDir, "$FILE_NAME.tmp")
    private val writeLock = Mutex()

    @Volatile
    private var registriesCache: Registries? = null

    private val flow: MutableStateFlow<OtConfig> = MutableStateFlow(load())

    override val config: StateFlow<OtConfig> = flow

    override fun snapshot(): OtConfig = flow.value

    override suspend fun update(transform: (OtConfig) -> OtConfig) {
        withContext(Dispatchers.IO) {
            writeLock.withLock {
                val current = flow.value
                val next = ConfigMigration.finish(transform(current), registries())
                if (next == current) return@withLock
                write(next)
                flow.value = next
            }
        }
    }

    private fun load(): OtConfig {
        val reg = registries()
        val source = when {
            file.isFile -> file
            tmp.isFile -> tmp // a crash between writing the temp file and the rename of the very first save
            else -> return OtConfig()
        }
        val text = try {
            source.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            OtLog.w(TAG, "config unreadable (${e.javaClass.simpleName}); using defaults")
            return OtConfig()
        }
        val parsed = ConfigMigration.parse(text, reg)
        if (parsed == null) {
            OtLog.e(TAG, "config is not valid JSON; moved aside to $FILE_NAME.bad")
            runCatching { AtomicFiles.move(source, File(source.parentFile, "$FILE_NAME.bad")) }
            return OtConfig()
        }
        if (parsed.droppedKeys.isNotEmpty()) OtLog.w(TAG, "config keys ignored: ${parsed.droppedKeys.joinToString()}")
        if (parsed.changed || source === tmp) {
            try {
                write(parsed.config)
            } catch (e: IOException) {
                OtLog.w(TAG, "could not persist the migrated config: ${e.javaClass.simpleName}")
            }
        }
        return parsed.config
    }

    private fun write(cfg: OtConfig) {
        try {
            AtomicFiles.write(file, tmp, WRITER.encodeToString(OtConfig.serializer(), cfg).toByteArray(Charsets.UTF_8))
        } catch (e: IOException) {
            OtLog.e(TAG, "could not write the config: ${e.javaClass.simpleName}")
        }
    }

    /** The Rust registries when the core is available; empty (enum fallbacks in `normalized`) otherwise. */
    private fun registries(): Registries {
        registriesCache?.let { return it }
        val fetched = try {
            core.registries()
        } catch (_: Exception) {
            return EMPTY
        } catch (_: LinkageError) {
            return EMPTY
        }
        registriesCache = fetched
        return fetched
    }

    private companion object {
        const val FILE_NAME = "config.json"
        const val TAG = "ConfigRepo"
        val EMPTY = Registries(emptyList(), emptyList())
        val WRITER: Json = Json(CoreJson.json) { prettyPrint = true }
    }
}
