package com.opentalk.android.audio

import android.content.Context
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.opentalk.android.api.ConfigRepository
import com.opentalk.android.api.Haptics
import com.opentalk.android.util.OtLog

/** The three predefined effects the bubble uses (mapped to [VibrationEffect] by [AndroidHaptics]). */
enum class HapticEffect { TICK, CLICK, HEAVY_CLICK }

/** Where effects go; a seam so the gate and the mapping are testable without a vibrator. */
fun interface HapticSink {
    fun play(effect: HapticEffect)
}

/**
 * Predefined vibration effects gated by `bubble.haptics` (PLAN 9): start = tick, stop = click, cancel = tick,
 * error = heavy click. A device without a vibrator, or any vibrator failure, is silently ignored.
 */
class AndroidHaptics internal constructor(
    private val config: ConfigRepository,
    private val sink: HapticSink,
) : Haptics {
    constructor(context: Context, config: ConfigRepository) : this(config, VibratorSink(context.applicationContext))

    override fun start() = emit(HapticEffect.TICK)
    override fun stop() = emit(HapticEffect.CLICK)
    override fun cancel() = emit(HapticEffect.TICK)
    override fun error() = emit(HapticEffect.HEAVY_CLICK)

    private fun emit(effect: HapticEffect) {
        if (!config.snapshot().bubble.haptics) return
        try {
            sink.play(effect)
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "vibration failed", e)
        }
    }

    private class VibratorSink(private val ctx: Context) : HapticSink {
        private val vibrator: Vibrator? by lazy {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                ctx.getSystemService(Vibrator::class.java)
            }
        }

        override fun play(effect: HapticEffect) {
            val v = vibrator?.takeIf { it.hasVibrator() } ?: return
            val id = when (effect) {
                HapticEffect.TICK -> VibrationEffect.EFFECT_TICK
                HapticEffect.CLICK -> VibrationEffect.EFFECT_CLICK
                HapticEffect.HEAVY_CLICK -> VibrationEffect.EFFECT_HEAVY_CLICK
            }
            v.vibrate(VibrationEffect.createPredefined(id))
        }
    }

    private companion object {
        const val TAG = "Haptics"
    }
}
