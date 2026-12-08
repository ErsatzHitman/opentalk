package com.opentalk.android.bubble

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import com.opentalk.android.model.UiPhase
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs

/** One golden picture: a state of the bubble at a fixed time, drawn at a fixed density on a fixed backdrop. */
data class GoldenCase(
    val name: String,
    val phase: UiPhase = UiPhase.IDLE,
    val dark: Boolean = false,
    val side: SnapMath.Edge = SnapMath.Edge.RIGHT,
    val sizeDp: Int = 40,
    /** Time since the phase began, in ms (the animator is driven with synthetic clocks, so it is exact). */
    val atMs: Double = 4000.0,
    val level: Float = 0f,
    val app: Boolean = false,
    val toast: ToastCase? = null,
    val backdrop: Int? = null,
)

data class ToastCase(val label: String, val error: Boolean, val retry: Boolean = false)

/**
 * Renders a [GoldenCase] with the production [BubbleAnimator], [BubbleLayout] and [BubbleRenderer] into a [Bitmap] (Robolectric
 * native graphics) and compares it with the PNG under `android/app/src/test/resources/golden/bubble`.
 * `UPDATE_GOLDENS=1` rewrites the files instead. Per-channel tolerance 2, at most 0.1 % of pixels outside it.
 */
object GoldenHarness {
    const val DENSITY = 2f
    const val TOLERANCE = 2
    const val MAX_DIFF_FRACTION = 0.001
    private const val SCREEN_W = 720
    private const val SCREEN_H = 1440

    fun render(c: GoldenCase): Bitmap {
        val unit = DENSITY * c.sizeDp / BubbleLayout.IDLE
        val p = BubbleLayout.Params()
        BubbleLayout.anchorFor(c.side, 0.5f, unit, DENSITY, SCREEN_W.toFloat(), SCREEN_H.toFloat(), 48f, 96f, p)
        p.unit = unit
        p.screenW = SCREEN_W.toFloat()
        p.screenH = SCREEN_H.toFloat()
        p.insetTop = 48f
        val renderer = BubbleRenderer()
        val animator = BubbleAnimator()
        val scene = BubbleScene()
        val geometry = BubbleLayout.Geometry()
        val toast = c.toast?.let {
            renderer.toastPainter.spec(7L, it.error, it.label, it.retry, 1600L, SCREEN_W / unit - 2f * BubbleLayout.TOAST_MARGIN, unit)
        }
        animator.setApp(c.app, false, 0.0)
        animator.setPhase(c.phase, 0.0)
        if (toast != null) animator.showToast(toast, 0.0)
        // drive the waveform the way the frame loop does: one tick per 16 ms
        var t = 0.0
        while (t < c.atMs) {
            animator.tick(t, c.level)
            t += 16.0
        }
        animator.tick(c.atMs, c.level)
        val want = BubbleLayout.Want(compact = 1f, cancel = true, app = c.app, toastW = toast?.width ?: 0f)
        val box = BubbleLayout.windowBox(p, want)
        animator.fill(scene, c.atMs)
        p.compact = scene.compact
        p.cancelE = scene.cancelE
        p.bubbleT = scene.bubbleT
        p.toastE = scene.toastE
        p.toastW = scene.toast?.width ?: 0f
        BubbleLayout.compute(p, geometry)
        val theme = if (c.dark) BubbleTheme.DARK else BubbleTheme.LIGHT
        val bitmap = Bitmap.createBitmap(box.width, box.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(c.backdrop ?: if (c.dark) Color.rgb(0x1B, 0x1C, 0x20) else Color.rgb(0xE9, 0xEC, 0xF1))
        renderer.draw(canvas, geometry, scene, theme, unit, 1f, box.left.toFloat(), box.top.toFloat())
        return bitmap
    }

    fun goldenDir(repoRoot: File): File = File(repoRoot, "android/app/src/test/resources/golden/bubble")

    fun updating(): Boolean = System.getenv("UPDATE_GOLDENS") == "1"

    /** Null when [bitmap] matches the golden `name`, else a description of the difference. */
    fun check(name: String, bitmap: Bitmap, repoRoot: File): String? {
        val file = File(goldenDir(repoRoot), "$name.png")
        val actual = toImage(bitmap)
        if (updating()) {
            file.parentFile.mkdirs()
            ImageIO.write(actual, "png", file)
            return null
        }
        if (!file.exists()) return "$name: missing golden ${file.path} (run with UPDATE_GOLDENS=1)"
        val expected = ImageIO.read(file)
        if (expected.width != actual.width || expected.height != actual.height) {
            return "$name: size ${actual.width}x${actual.height}, golden ${expected.width}x${expected.height}"
        }
        var differing = 0
        var worst = 0
        for (y in 0 until actual.height) for (x in 0 until actual.width) {
            val a = actual.getRGB(x, y)
            val e = expected.getRGB(x, y)
            val d = maxOf(
                abs((a ushr 24) - (e ushr 24)),
                abs(((a shr 16) and 0xFF) - ((e shr 16) and 0xFF)),
                abs(((a shr 8) and 0xFF) - ((e shr 8) and 0xFF)),
                abs((a and 0xFF) - (e and 0xFF)),
            )
            if (d > TOLERANCE) differing++
            if (d > worst) worst = d
        }
        val fraction = differing.toDouble() / (actual.width * actual.height)
        if (fraction > MAX_DIFF_FRACTION) {
            val out = File(System.getProperty("java.io.tmpdir"), "opentalk-golden-actual/$name.png")
            runCatching {
                out.parentFile.mkdirs()
                ImageIO.write(actual, "png", out)
            }
            return "$name: $differing px (${"%.3f".format(fraction * 100)} %) differ by more than $TOLERANCE, worst $worst"
        }
        return null
    }

    private fun toImage(b: Bitmap): BufferedImage {
        val img = BufferedImage(b.width, b.height, BufferedImage.TYPE_INT_ARGB)
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        img.setRGB(0, 0, b.width, b.height, px, 0, b.width)
        return img
    }
}
