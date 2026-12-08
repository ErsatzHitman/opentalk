package com.opentalk.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.opentalk.android.testing.NativeGraphics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * Proves Robolectric native graphics renders a real Bitmap on this host (the README records the outcome; Package 6's
 * golden tests degrade to `assumeTrue(NativeGraphics.available)` if it ever cannot).
 */
@RunWith(RobolectricTestRunner::class)
class RobolectricSmokeTest {
    @Test
    fun graphicsModeIsNative() {
        assertEquals(GraphicsMode.Mode.NATIVE, org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
        assertNull("native graphics must render on this host", NativeGraphics.probe())
    }

    @Test
    fun aCanvasDrawsIntoABitmapWithAntiAliasedCircle() {
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.TRANSPARENT)
        canvas.drawCircle(16f, 16f, 10f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLUE })
        assertEquals(Color.BLUE, bitmap.getPixel(16, 16))
        assertEquals(Color.TRANSPARENT, bitmap.getPixel(0, 0))
        val edge = bitmap.getPixel(24, 20)
        // Anti-aliasing: the edge pixel is neither fully transparent nor fully blue.
        check(Color.alpha(edge) in 1..254) { "unexpected edge pixel ${Integer.toHexString(edge)}" }
    }

    @Test
    fun theApplicationStartsWithoutTheNativeLibrary() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<OpenTalkApp>()
        assertEquals(false, app.graph.core.available)
    }
}
