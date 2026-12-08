package com.opentalk.android.access

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.core.graphics.createBitmap
import com.opentalk.android.api.AppIconProvider
import com.opentalk.android.util.OtLog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * App icons and labels through `PackageManager` (PLAN 8.4): the icon is drawn into a `Bitmap` of the requested size,
 * cached LRU 16 entries / 1 MB. Visibility comes from the manifest `<queries>` LAUNCHER intent (no
 * `QUERY_ALL_PACKAGES`); a package the system hides or that is gone gives `null`, never an exception.
 */
class PackageAppIconProvider(
    context: Context,
    private val drawDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : AppIconProvider {
    private val pm: PackageManager = context.applicationContext.packageManager
    private val cache = IconCache<String, Bitmap>(MAX_ENTRIES, MAX_BYTES) { it.allocationByteCount.toLong() }

    override suspend fun icon(packageName: String, sizePx: Int): Bitmap? {
        if (packageName.isEmpty() || sizePx <= 0) return null
        val size = sizePx.coerceAtMost(MAX_SIZE_PX)
        val key = "$packageName@$size"
        cache.get(key)?.let { return it }
        return withContext(drawDispatcher) {
            try {
                val drawable = pm.getApplicationIcon(packageName).mutate()
                val bitmap = createBitmap(size, size)
                val canvas = Canvas(bitmap)
                drawable.setBounds(0, 0, size, size)
                drawable.draw(canvas)
                cache.put(key, bitmap)
                bitmap
            } catch (_: PackageManager.NameNotFoundException) {
                null
            } catch (e: RuntimeException) {
                OtLog.w(TAG, "icon draw failed for $packageName", e)
                null
            }
        }
    }

    override fun label(packageName: String): String? = AppLabels.label(pm, packageName)

    companion object {
        const val MAX_ENTRIES = 16
        const val MAX_BYTES = 1024L * 1024L
        private const val MAX_SIZE_PX = 512
        private const val TAG = "OtAccess"
    }
}

/**
 * Application labels with the same "unknown package gives null" rule. A miss is remembered for [MISS_TTL_MS] too: the
 * manifest `<queries>` only exposes launcher apps, so packages such as the permission controller always miss, and each
 * miss is a binder round trip that the accessibility service would repeat on every window or focus event.
 */
internal object AppLabels {
    const val MISS_TTL_MS = 60_000L
    private const val MAX_MISSES = 64

    /** Clock seam for tests. */
    @Volatile
    var now: () -> Long = { android.os.SystemClock.elapsedRealtime() }

    private val cache = IconCache<String, String>(maxEntries = 64, maxWeight = 16 * 1024L) { it.length.toLong() * 2 }
    private val misses = HashMap<String, Long>()

    fun label(pm: PackageManager, packageName: String): String? {
        if (packageName.isEmpty()) return null
        cache.get(packageName)?.let { return it }
        if (recentlyMissed(packageName)) return null
        return try {
            val label = pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
            if (label.isNotEmpty()) cache.put(packageName, label)
            label.ifEmpty { null }
        } catch (_: PackageManager.NameNotFoundException) {
            remember(packageName)
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun recentlyMissed(packageName: String): Boolean = synchronized(misses) {
        val at = misses[packageName] ?: return false
        if (now() - at < MISS_TTL_MS) return true
        misses.remove(packageName)
        false
    }

    private fun remember(packageName: String) = synchronized(misses) {
        if (misses.size >= MAX_MISSES) misses.clear()
        misses[packageName] = now()
    }

    /** Forgets every remembered miss (tests). */
    fun clearMisses() = synchronized(misses) { misses.clear() }
}
