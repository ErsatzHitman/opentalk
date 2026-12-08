package com.opentalk.android.access

import android.content.Context
import android.graphics.Bitmap
import com.opentalk.android.api.AppIconProvider

/** App icons and labels through `PackageManager`, LRU 16 / 1 MB (Package 7). */
@Suppress("unused") // P0 stub: the context is used by Package 7
class PackageAppIconProvider(private val context: Context) : AppIconProvider {
    override suspend fun icon(packageName: String, sizePx: Int): Bitmap? = null
    override fun label(packageName: String): String? = null
}
