package com.opentalk.android.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Pure port of `daemon/audio/resample.rs`: streaming polyphase Blackman-windowed sinc resampler (mono).
 *
 * Output sample `n` is centred on input position `n * in / out`. With `g = gcd(in, out)` the fractional position takes
 * only `out / g` distinct phases, so each phase gets a precomputed, DC-normalised kernel and the hot loop is a plain dot
 * product. Constants are the desktop ones: 8 zero crossings, cutoff 0.45 of the lower Nyquist rate.
 *
 * Not thread-safe; one instance per stream. [create] returns null when no conversion is needed (same rate) or a rate
 * is not positive.
 */
class Resampler private constructor(
    private val phases: Int,
    private val step: Int,
    private val half: Int,
    private val table: FloatArray,
) {
    private val taps = 2 * half

    /** Input history; `buf[0]` is the oldest sample still needed. */
    private var buf = FloatArray(max(4096, taps * 4))
    private var len = half - 1 // primed with silence so the first outputs see zeros before t = 0

    /** Next output centre, in 1/[phases] input samples relative to `buf[0]`. */
    private var pos = (half - 1) * phases

    /** Feeds [count] input samples and returns every output sample that is now computable. */
    fun process(input: FloatArray, count: Int = input.size): FloatArray {
        require(count in 0..input.size)
        ensure(len + count)
        System.arraycopy(input, 0, buf, len, count)
        len += count
        // Upper bound on outputs: remaining span divided by the step, plus one.
        var out = FloatArray(max(16, (len * phases) / step + 2))
        var n = 0
        while (true) {
            val i = pos / phases
            if (i + half >= len) break
            val p = pos % phases
            val start = i + 1 - half
            val row = p * taps
            var acc = 0f
            for (k in 0 until taps) acc += buf[start + k] * table[row + k]
            if (n == out.size) out = out.copyOf(out.size * 2)
            out[n++] = acc
            pos += step
        }
        // Drop history that no future output can reach.
        val keepFrom = min(max((pos / phases + 1) - half, 0), len)
        if (keepFrom > 0) {
            System.arraycopy(buf, keepFrom, buf, 0, len - keepFrom)
            len -= keepFrom
            pos -= keepFrom * phases
        }
        return if (n == out.size) out else out.copyOf(n)
    }

    /** Converts PCM16 in, PCM16 out (clamped, rounded to nearest). */
    fun processShorts(input: ShortArray, count: Int = input.size): ShortArray {
        val f = FloatArray(count) { input[it] * INV_FULL_SCALE }
        return toShorts(process(f, count))
    }

    /** Flushes the tail by feeding silence, so the last input samples are fully represented. */
    fun finish(): FloatArray = process(FloatArray(half))

    fun finishShorts(): ShortArray = toShorts(finish())

    private fun ensure(needed: Int) {
        if (needed > buf.size) buf = buf.copyOf(max(needed, buf.size * 2))
    }

    companion object {
        /** Zero crossings of the sinc kept on each side of the centre tap. */
        const val ZERO_CROSSINGS = 8.0

        /** Cutoff (cycles per input sample) is this fraction of the lower Nyquist rate. */
        const val CUTOFF = 0.45

        private const val INV_FULL_SCALE = 1f / 32768f

        fun create(rateIn: Int, rateOut: Int): Resampler? {
            if (rateIn <= 0 || rateOut <= 0 || rateIn == rateOut) return null
            val g = gcd(rateIn, rateOut)
            val phases = rateOut / g
            val step = rateIn / g
            // Cutoff in cycles per input sample (half of 1.0 is the input Nyquist).
            val fc = CUTOFF * min(rateOut.toDouble() / rateIn.toDouble(), 1.0)
            val half = max(ceil(ZERO_CROSSINGS / (2.0 * fc)).toInt(), 2)
            val taps = 2 * half
            val table = FloatArray(phases * taps)
            val tmp = DoubleArray(taps)
            for (p in 0 until phases) {
                val frac = p.toDouble() / phases.toDouble()
                var sum = 0.0
                for (k in 0 until taps) {
                    val j = k.toDouble() - (half.toDouble() - 1.0)
                    val t = j - frac
                    val v = if (abs(t) >= half.toDouble()) 0.0 else 2.0 * fc * sinc(2.0 * fc * t) * blackman(t / half.toDouble())
                    tmp[k] = v
                    sum += v
                }
                val norm = if (abs(sum) > 1e-12) 1.0 / sum else 1.0
                for (k in 0 until taps) table[p * taps + k] = (tmp[k] * norm).toFloat()
            }
            return Resampler(phases, step, half, table)
        }

        fun toShorts(f: FloatArray): ShortArray = ShortArray(f.size) { floatToShort(f[it]) }

        fun floatToShort(x: Float): Short {
            val v = Math.round(x * 32768f)
            return v.coerceIn(-32768, 32767).toShort()
        }

        private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

        /** `x` in [-1, 1]. */
        private fun blackman(x: Double): Double = 0.42 + 0.5 * cos(PI * x) + 0.08 * cos(2.0 * PI * x)

        private fun sinc(x: Double): Double = if (abs(x) < 1e-12) 1.0 else sin(PI * x) / (PI * x)
    }
}
