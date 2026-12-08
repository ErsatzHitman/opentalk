package com.opentalk.android.util

/** API level seam: pure classes read [int] instead of `Build.VERSION.SDK_INT` (tests set `Sdk.supplier = { 34 }`). */
object Sdk {
    @Volatile
    var supplier: () -> Int = { android.os.Build.VERSION.SDK_INT }

    val int: Int get() = supplier()
}
