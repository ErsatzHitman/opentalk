package com.opentalk.android.audio

import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Port of `daemon/audio/meter.rs`: turns 16 kHz mono PCM into the display level (0.0 .. 1.0) the bubble's waveform
 * shows, with a noise gate that makes silence exactly 0.0.
 *
 * Pipeline, per sample then per 10 ms hop: a one-pole ~70 Hz high-pass; power over the latest 20 ms evaluated every
 * 10 ms whatever the packet size; adaptive noise floor in dB (snaps down at once, creeps up 6 dB/s while the gate is
 * shut and 1.5 dB/s while open, clamped -66..-38 dBFS, only tracks downwards during the first 300 ms); a gate with
 * hysteresis (opens above `max(floor + 9, -48)`, closes after 150 ms below `max(floor + 5, -52)`); and the bar level
 * `min(1, (rms * 8)^0.75)` with a dead zone under RMS 0.004. The gate, floor and reference only feed diagnostics.
 *
 * Allocation-free after construction apart from the [Hop] handed to the callback; not thread-safe.
 */
class LevelMeter {
    /** Result of one 10 ms hop. */
    data class Hop(
        /** Bar level in 0..1; exactly 0.0 in the dead zone. */
        val level: Float,
        /** The gate is open. */
        val open: Boolean,
        /** Power of the latest 20 ms in dBFS (-120 for digital silence). */
        val db: Float,
    )

    /** Running totals for diagnostics. */
    data class Stats(val hops: Long, val openHops: Long, val floorDb: Float)

    private var x1 = 0f
    private var y1 = 0f
    private var primed = false
    private val sq = FloatArray(WINDOW)
    private var pos = 0
    private var filled = 0
    private var acc = 0
    private var hopNo = 0
    private var floorDb = FLOOR_MAX_DB
    private var refDb = REF_MIN_DB
    private var open = false
    private var belowMs = 0f
    private var hops = 0L
    private var openHops = 0L

    /** Feeds [count] samples of [pcm]; [emit] is called once per completed 10 ms hop. */
    fun push(pcm: ShortArray, count: Int = pcm.size, emit: (Hop) -> Unit) {
        for (i in 0 until count) {
            val x = pcm[i] * (1f / 32768f)
            // the first sample primes the filter, so a constant offset gives exactly 0 from the start
            val y = if (primed) x - x1 + HPF_R * y1 else 0f
            primed = true
            x1 = x
            y1 = y
            sq[pos] = y * y
            pos = if (pos + 1 == WINDOW) 0 else pos + 1
            filled = min(filled + 1, WINDOW)
            acc += 1
            if (acc == HOP) {
                acc = 0
                emit(hop())
            }
        }
    }

    fun stats(): Stats = Stats(hops, openHops, floorDb)

    /** Open threshold (dBFS) for the current floor. */
    fun openDb(): Float = max(floorDb + OPEN_ABOVE_FLOOR_DB, OPEN_MIN_DB)

    /** Close threshold (dBFS) for the current floor. */
    fun closeDb(): Float = max(floorDb + CLOSE_ABOVE_FLOOR_DB, CLOSE_MIN_DB)

    private fun hop(): Hop {
        var sum = 0f
        val n = min(filled, WINDOW)
        for (i in 0 until n) sum += sq[i]
        val db = powerDb(sum / max(filled, 1))
        hopNo = if (hopNo == Int.MAX_VALUE) hopNo else hopNo + 1
        val dt = HOP_MS / 1000f

        // noise floor
        if (db < floorDb) {
            floorDb = max(db, FLOOR_MIN_DB)
        } else if (hopNo > SEED_HOPS) {
            val rate = if (open) FLOOR_RISE_OPEN_DB_S else FLOOR_RISE_SHUT_DB_S
            floorDb = min(floorDb + rate * dt, db)
        }
        floorDb = floorDb.coerceIn(FLOOR_MIN_DB, FLOOR_MAX_DB)

        // gate
        val openDb = openDb()
        val closeDb = closeDb()
        if (!open) {
            if (db > openDb) {
                open = true
                belowMs = 0f
            }
        } else if (db < closeDb) {
            belowMs += HOP_MS
            if (belowMs >= HOLD_MS) open = false
        } else {
            belowMs = 0f
        }

        // display reference: a quick attack to speech peaks, a slow fall
        if (open && db > refDb) {
            refDb += (db - refDb) * (1f - exp(-HOP_MS / REF_ATTACK_MS))
        } else {
            refDb -= REF_DECAY_DB_S * dt
        }
        refDb = refDb.coerceIn(REF_MIN_DB, REF_MAX_DB)

        hops += 1
        if (open) openHops += 1
        // The bar level is OpenWhispr's: straight from the RMS, no gate in the way.
        return Hop(barLevel(10f.pow(db / 20f)), open, db)
    }

    companion object {
        /** Samples per analysis hop (10 ms at 16 kHz). */
        const val HOP = 160

        /** Samples in the analysis window (20 ms). */
        const val WINDOW = 320
        private const val HOP_MS = 10f

        /** High-pass corner: `1 - 2 pi f / fs` for 70 Hz at 16 kHz. */
        const val HPF_R = 0.9725f

        /** The floor only tracks downwards for this many hops after the start. */
        private const val SEED_HOPS = 30
        const val FLOOR_MIN_DB = -66f
        const val FLOOR_MAX_DB = -38f
        private const val FLOOR_RISE_SHUT_DB_S = 6f
        private const val FLOOR_RISE_OPEN_DB_S = 1.5f

        const val OPEN_ABOVE_FLOOR_DB = 9f
        const val CLOSE_ABOVE_FLOOR_DB = 5f
        const val OPEN_MIN_DB = -48f
        const val CLOSE_MIN_DB = -52f

        /** How long the level must stay under the close threshold before the gate shuts. */
        const val HOLD_MS = 150f

        const val REF_MIN_DB = -34f
        const val REF_MAX_DB = -10f
        private const val REF_ATTACK_MS = 50f
        private const val REF_DECAY_DB_S = 3f

        /** RMS under this is room noise: the bars stay flat (about -48 dBFS). */
        const val DEAD_ZONE_RMS = 0.004f
        const val LEVEL_GAIN = 8f
        const val LEVEL_EXPONENT = 0.75f

        /** Bar level 0..1 of an RMS amplitude (full scale 1.0); exactly 0.0 inside the dead zone. */
        fun barLevel(rms: Float): Float {
            if (!rms.isFinite() || rms < DEAD_ZONE_RMS) return 0f
            return min((rms * LEVEL_GAIN).pow(LEVEL_EXPONENT), 1f)
        }

        private fun powerDb(meanSquare: Float): Float = 10f * log10(meanSquare + 1e-12f)
    }
}
