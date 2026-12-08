package com.opentalk.android.access

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class PackageAppIconProviderTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val pm = context.packageManager
    private val provider = PackageAppIconProvider(context, kotlinx.coroutines.Dispatchers.Unconfined)

    private fun install(pkg: String, label: String, color: Int = Color.RED) {
        val info = PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply {
                packageName = pkg
                name = label
                nonLocalizedLabel = label
            }
        }
        shadowOf(pm).installPackage(info)
        shadowOf(pm).setApplicationIcon(pkg, ColorDrawable(color))
    }

    @Test
    fun unknownPackageGivesNullNotAnException() = runTest {
        assertNull(provider.icon("com.does.not.exist", 48))
        assertNull(provider.label("com.does.not.exist"))
    }

    @Test
    fun aMissIsRememberedForAWhileThenLookedUpAgain() {
        var t = 1_000L
        val original = AppLabels.now
        AppLabels.now = { t }
        AppLabels.clearMisses()
        try {
            assertNull(provider.label("com.late.install"))
            install("com.late.install", "Late App")
            assertNull("the negative answer is served from the cache", provider.label("com.late.install"))
            t += AppLabels.MISS_TTL_MS + 1
            assertEquals("Late App", provider.label("com.late.install"))
        } finally {
            AppLabels.now = original
            AppLabels.clearMisses()
        }
    }

    @Test
    fun degenerateArgumentsGiveNull() = runTest {
        assertNull(provider.icon("", 48))
        assertNull(provider.icon("com.x", 0))
        assertNull(provider.icon("com.x", -3))
        assertNull(provider.label(""))
    }

    @Test
    fun knownPackageIsDrawnIntoABitmapOfTheRequestedSize() = runTest {
        install("com.icon.red", "Red App", Color.RED)
        val bmp = provider.icon("com.icon.red", 48)
        assertNotNull(bmp)
        assertEquals(48, bmp!!.width)
        assertEquals(48, bmp.height)
        assertEquals(Bitmap.Config.ARGB_8888, bmp.config)
        assertEquals(Color.RED, bmp.getPixel(24, 24))
    }

    @Test
    fun labelComesFromThePackageManager() {
        install("com.icon.label", "Label App")
        assertEquals("Label App", provider.label("com.icon.label"))
    }

    @Test
    fun theSameKeyIsServedFromTheCache() = runTest {
        install("com.icon.cache", "Cache App")
        val first = provider.icon("com.icon.cache", 32)
        assertSame(first, provider.icon("com.icon.cache", 32))
        assertNotNull(provider.icon("com.icon.cache", 64)) // another size is another entry
    }

    @Test
    fun cacheBudgetIs16EntriesAndOneMegabyte() {
        assertEquals(16, PackageAppIconProvider.MAX_ENTRIES)
        assertEquals(1_048_576L, PackageAppIconProvider.MAX_BYTES)
    }

    @Test
    fun oversizedRequestsAreCappedAndStillAnswered() = runTest {
        install("com.icon.big", "Big")
        val bmp = provider.icon("com.icon.big", 4000)
        assertEquals(512, bmp!!.width)
    }
}
