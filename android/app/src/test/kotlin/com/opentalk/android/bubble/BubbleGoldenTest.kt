package com.opentalk.android.bubble

import android.graphics.Color
import com.opentalk.android.model.UiPhase
import com.opentalk.android.testing.Fixtures
import com.opentalk.android.testing.NativeGraphics
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Golden pictures of the bubble (PLAN 15): idle, preparing, recording at 0 / 0.5 / 1, thinking at three glow angles, the three
 * toasts, light and dark, docked left and right, three sizes. Skipped (not failed) when native graphics cannot render on
 * the host.
 */
@RunWith(RobolectricTestRunner::class)
class BubbleGoldenTest {
    private fun run(cases: List<GoldenCase>) {
        assumeTrue("Robolectric native graphics unavailable", NativeGraphics.available)
        val androidDir = Fixtures.androidDir()
        val failures = cases.mapNotNull { GoldenHarness.check(it.name, GoldenHarness.render(it), androidDir) }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private fun both(base: GoldenCase): List<GoldenCase> = listOf(
        base.copy(name = "${base.name}_light", dark = false),
        base.copy(name = "${base.name}_dark", dark = true),
    )

    @Test
    fun idleAndPreparing() = run(
        both(GoldenCase("idle", UiPhase.IDLE)) +
            both(GoldenCase("preparing", UiPhase.PREPARING, atMs = 1000.0)),
    )

    @Test
    fun recordingAtThreeLevels() = run(
        listOf(0f, 0.5f, 1f).flatMap { level ->
            both(GoldenCase("recording_l${(level * 100).toInt()}", UiPhase.RECORDING, level = level, atMs = 3000.0))
        },
    )

    @Test
    fun thinkingAtThreeAngles() = run(
        // glow elapsed 1600 / 2000 / 2400 ms: angles 0, 90 and 180 degrees (plus the entrance that ran for 0)
        listOf(1600.0, 2000.0, 2400.0).flatMap { at ->
            both(GoldenCase("thinking_t${at.toInt()}", UiPhase.THINKING, atMs = at))
        },
    )

    @Test
    fun toasts() = run(
        both(GoldenCase("toast_copied", toast = ToastCase("Copied", error = false), atMs = 800.0)) +
            both(GoldenCase("toast_error", toast = ToastCase("Transcription failed", error = true), atMs = 800.0)) +
            both(GoldenCase("toast_error_retry", toast = ToastCase("Network error", error = true, retry = true), atMs = 800.0)),
    )

    @Test
    fun dockedLeftAndRight() = run(
        listOf(SnapMath.Edge.LEFT, SnapMath.Edge.RIGHT).flatMap { side ->
            val s = side.name.lowercase()
            both(GoldenCase("dock_${s}_idle", UiPhase.IDLE, side = side)) +
                both(GoldenCase("dock_${s}_recording", UiPhase.RECORDING, side = side, level = 0.5f, atMs = 3000.0, app = true)) +
                both(GoldenCase("dock_${s}_thinking", UiPhase.THINKING, side = side, atMs = 2000.0)) +
                both(GoldenCase("dock_${s}_toast", UiPhase.IDLE, side = side, toast = ToastCase("Copied", error = false), atMs = 800.0))
        },
    )

    @Test
    fun threeSizes() = run(
        listOf(32, 40, 64).flatMap { size ->
            both(GoldenCase("size${size}_idle", UiPhase.IDLE, sizeDp = size)) +
                both(GoldenCase("size${size}_recording", UiPhase.RECORDING, sizeDp = size, level = 0.5f, atMs = 3000.0)) +
                both(GoldenCase("size${size}_thinking", UiPhase.THINKING, sizeDp = size, atMs = 2000.0))
        },
    )

    @Test
    fun overBusyBackdrops() = run(
        listOf(
            GoldenCase("over_white_idle", UiPhase.IDLE, backdrop = Color.WHITE),
            GoldenCase("over_black_recording", UiPhase.RECORDING, dark = true, backdrop = Color.BLACK, level = 0.5f, atMs = 3000.0),
        ),
    )

    @Test
    fun theRendererIsDeterministic() {
        assumeTrue("Robolectric native graphics unavailable", NativeGraphics.available)
        val c = GoldenCase("det", UiPhase.RECORDING, level = 0.5f, atMs = 3000.0)
        val a = GoldenHarness.render(c)
        val b = GoldenHarness.render(c)
        assertTrue(a.sameAs(b))
    }
}
