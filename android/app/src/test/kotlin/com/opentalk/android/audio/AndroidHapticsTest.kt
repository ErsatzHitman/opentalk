package com.opentalk.android.audio

import com.opentalk.android.model.BubblePrefs
import com.opentalk.android.model.OtConfig
import com.opentalk.android.testing.FakeConfigRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class AndroidHapticsTest {
    private val played = ArrayList<HapticEffect>()
    private val sink = HapticSink { played += it }

    private fun haptics(enabled: Boolean) =
        AndroidHaptics(FakeConfigRepository(OtConfig(bubble = BubblePrefs(haptics = enabled))), sink)

    @Test
    fun `each call maps to its predefined effect`() {
        val h = haptics(true)
        h.start()
        h.stop()
        h.cancel()
        h.error()
        assertEquals(listOf(HapticEffect.TICK, HapticEffect.CLICK, HapticEffect.TICK, HapticEffect.HEAVY_CLICK), played)
    }

    @Test
    fun `nothing is played when haptics are off`() {
        val h = haptics(false)
        h.start(); h.stop(); h.cancel(); h.error()
        assertEquals(emptyList<HapticEffect>(), played)
    }

    @Test
    fun `the preference is read at every call`() = runBlocking {
        val repo = FakeConfigRepository(OtConfig(bubble = BubblePrefs(haptics = true)))
        val h = AndroidHaptics(repo, sink)
        h.start()
        repo.update { it.copy(bubble = it.bubble.copy(haptics = false)) }
        h.start()
        assertEquals(1, played.size)
    }

    @Test
    fun `a failing vibrator never throws`() {
        val h = AndroidHaptics(FakeConfigRepository(), HapticSink { throw IllegalStateException("no vibrator") })
        h.error()
    }
}
