package com.opentalk.android.testing

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint

/**
 * Whether Robolectric native graphics (`GraphicsMode.NATIVE`) really renders on this host. Only valid inside a
 * Robolectric test. Golden tests guard with `assumeTrue(NativeGraphics.available)`; `RobolectricSmokeTest` records the
 * outcome in the README.
 */
object NativeGraphics {
    val available: Boolean by lazy { probe() == null }

    /** Null when drawing works, else the failure. */
    fun probe(): Throwable? = try {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        canvas.drawRect(2f, 2f, 6f, 6f, Paint().apply { color = Color.RED; isAntiAlias = false })
        check(bitmap.getPixel(4, 4) == Color.RED) { "native graphics did not render the rectangle" }
        check(bitmap.getPixel(0, 0) == Color.WHITE) { "native graphics did not render the background" }
        null
    } catch (t: Throwable) {
        t
    }
}
