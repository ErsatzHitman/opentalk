package com.opentalk.android.bubble

import com.opentalk.android.bubble.anim.EntranceTimeline
import com.opentalk.android.bubble.anim.Easing
import com.opentalk.android.bubble.anim.GlowMath
import com.opentalk.android.bubble.anim.Spring
import com.opentalk.android.bubble.anim.Springs
import com.opentalk.android.bubble.anim.Track
import com.opentalk.android.bubble.anim.WaveformModel
import com.opentalk.android.model.UiPhase
import kotlin.math.abs

/** What the capsule over the bubble says. [width] is the capsule width at rest in logical px (label already measured). */
class ToastSpec(
    val id: Long,
    val isError: Boolean,
    val label: String,
    val retry: Boolean,
    val width: Float,
    val holdMs: Long,
)

/** Everything the renderer needs for one frame. Reused: [BubbleAnimator.fill] overwrites every field. */
class BubbleScene {
    var phase = UiPhase.IDLE

    /** 0 = idle circle, 1 = recording capsule. */
    var compact = 0f

    /** Logo opacity including the dim of PREPARING and the pulse. */
    var logoAlpha = 1f

    /** Border strength multiplier (1, or 0.6 while preparing / thinking). */
    var edge = 1f
    var glow = 0f

    /** ms since the glow became active, or -1 when it is not (angle 0, halo at its base). */
    var glowElapsed = -1.0
    var waveAlpha = 0f
    val heights = FloatArray(WaveformModel.BARS)
    var cancelE = 0f
    var bubbleT = 0f

    /** Weight of the current app icon (1 when settled); the previous icon fades out with 1 - this. */
    var iconMix = 1f
    var toastE = 0f
    var toast: ToastSpec? = null
    var toastHeld = false
    var cancelPressed = false
}

/**
 * The animation state of the overlay: the Android counterpart of `pill/model.rs` `RenderState` (without hover,
 * hidden or unavailable looks). Pure: every output is a function of the inputs and the time argument, so the
 * JVM tests and the Robolectric goldens drive it with synthetic clocks.
 */
class BubbleAnimator {
    var phase = UiPhase.IDLE
        private set
    var hasApp = false
        private set

    private val compact = Track(0f)
    private val edge = Track(1f)
    private val dim = Track(1f)
    private val waveLive = Track(0f)
    private val glow = Track(0f)
    private val bubble = Track(0f)
    private val iconSwap = Track(1f)
    private val cancel = Spring(0f)
    private val toastE = Spring(0f)
    private val wave = WaveformModel()
    private var recStart = Double.NaN
    private var pulseSince = Double.NaN
    private var glowSince = Double.NaN

    private var toast: ToastSpec? = null
    private var toastUntil = Double.NaN
    private var toastHeld = false

    /** Id of the toast whose hold ran out and was tucked by [tick]. */
    var expiredToastId: Long = NO_TOAST
        private set

    /** The toast is on screen or on its way. */
    val currentToast: ToastSpec? get() = toast

    fun setPhase(next: UiPhase, now: Double) {
        if (next == phase) return
        val prev = phase
        phase = next
        if (next == UiPhase.PREPARING || next == UiPhase.RECORDING) tuckToast(now) // a new dictation tucks a lingering toast
        val entering = next == UiPhase.RECORDING && prev != UiPhase.RECORDING
        if (prev == UiPhase.RECORDING && next != UiPhase.RECORDING) wave.end(now)
        if (entering) {
            wave.begin(now)
            recStart = now
        } else if (next != UiPhase.RECORDING) {
            recStart = Double.NaN
        }
        if (next == UiPhase.PREPARING && prev != UiPhase.PREPARING) pulseSince = now
        if (next != UiPhase.PREPARING) pulseSince = Double.NaN
        sync(now, entering && compact.target < 0.5f)
    }

    /**
     * The app bubble is wanted when [present] (a target is known and `show_app_bubble` is on). [iconChanged] cross-fades a
     * visible icon; the first icon of a dictation fades in with the bubble itself.
     */
    fun setApp(present: Boolean, iconChanged: Boolean, now: Double) {
        if (present && iconChanged && hasApp && bubble.value(now) > 0.02f) {
            iconSwap.snap(0f)
            iconSwap.setAt(now, 1f, EntranceTimeline.ICON_SWAP_MS, Easing.CSS_EASE_OUT)
        } else if (!present) {
            iconSwap.snap(1f)
        }
        hasApp = present
        sync(now, false)
    }

    /** Pops [spec] out of the top of the bubble; one already out takes the new content and holds again. */
    fun showToast(spec: ToastSpec, now: Double) {
        if (toastE.target < 0.5f) toastE.set(now, 1f, Springs.CANCEL_POP)
        toast = spec
        toastUntil = now + spec.holdMs
        toastHeld = false
        expiredToastId = NO_TOAST
    }

    /** Tuck the toast back into the bubble now (a tap, a new dictation, the controller cleared it). */
    fun tuckToast(now: Double) {
        toastUntil = Double.NaN
        toastHeld = false
        if (toastE.target > 0.5f) toastE.set(now, 0f, Springs.CANCEL_TUCK)
    }

    /** Finger on (or off) an error toast: it stays out while held and [TOAST_LINGER_MS] after. */
    fun setToastHeld(held: Boolean, now: Double) {
        if (held == toastHeld || toastUntil.isNaN()) return
        toastHeld = held
        if (!held) toastUntil = maxOf(toastUntil, now + TOAST_LINGER_MS)
    }

    /** Advance the waveform and the toast hold. Returns true when a toast's hold ran out in this call. */
    fun tick(now: Double, level: Float): Boolean {
        if (phase == UiPhase.RECORDING) wave.tick(now, level)
        var expired = false
        val spec = toast
        if (spec != null && !toastUntil.isNaN() && !toastHeld && now >= toastUntil) {
            expiredToastId = spec.id
            tuckToast(now)
            expired = true
        }
        if (spec != null && toastUntil.isNaN() && !toastE.isActive(now) && toastE.value(now) <= 0.003f) {
            toast = null
        }
        return expired
    }

    private fun retarget(track: Track, now: Double, to: Float, dur: Double, ease: com.opentalk.android.bubble.anim.Bezier) {
        if (abs(track.target - to) > 1e-4f) track.setAt(now, to, dur, ease)
    }

    private fun sync(now: Double, enteringCompact: Boolean) {
        val busy = phase != UiPhase.IDLE
        val rec = phase == UiPhase.RECORDING
        val thinking = phase == UiPhase.THINKING
        // chrome
        retarget(edge, now, if (phase == UiPhase.PREPARING || thinking) 0.6f else 1f, EntranceTimeline.CHROME_MS, Easing.CSS_EASE_OUT)
        retarget(dim, now, if (phase == UiPhase.PREPARING) 0.7f else 1f, EntranceTimeline.CHROME_MS, Easing.CSS_EASE_OUT)
        // footprint
        if (enteringCompact) {
            retarget(compact, now, 0f, EntranceTimeline.EXPAND_MS, Easing.HOUSE)
            compact.setAt(now + EntranceTimeline.HOLD_MS, 1f, EntranceTimeline.EXPAND_MS, Easing.HOUSE)
        } else {
            retarget(compact, now, if (rec) 1f else 0f, EntranceTimeline.EXPAND_MS, Easing.HOUSE)
        }
        // waveform
        val at = if (!recStart.isNaN()) maxOf(recStart + EntranceTimeline.WAVEFORM_AT_MS, now) else now
        if (enteringCompact) {
            retarget(waveLive, now, 0f, EntranceTimeline.WAVEFORM_FADE_MS, Easing.TW_EASE_OUT)
            waveLive.setAt(now + EntranceTimeline.WAVEFORM_AT_MS, 1f, EntranceTimeline.WAVEFORM_FADE_MS, Easing.TW_EASE_OUT)
        } else if (!(rec && at > now)) {
            retarget(waveLive, at, if (rec) 1f else 0f, EntranceTimeline.WAVEFORM_FADE_MS, Easing.TW_EASE_OUT)
        }
        // glow
        if (thinking && glowSince.isNaN()) glowSince = now
        if (!thinking) glowSince = Double.NaN
        retarget(glow, now, if (thinking) 1f else 0f, EntranceTimeline.CHROME_MS, Easing.CSS_EASE_OUT)
        // cancel button
        val wantCancel = if (busy) 1f else 0f
        if (abs(cancel.target - wantCancel) > 1e-4f) {
            cancel.set(now, wantCancel, if (wantCancel > 0.5f) Springs.CANCEL_POP else Springs.CANCEL_TUCK)
        }
        // app bubble: fades in with the expansion
        if (hasApp && busy) {
            val start = if (!recStart.isNaN()) maxOf(recStart + EntranceTimeline.HOLD_MS, now) else now
            if (abs(bubble.target - 1f) > 1e-4f) bubble.setAt(start, 1f, EntranceTimeline.EXPAND_MS, Easing.HOUSE)
        } else {
            retarget(bubble, now, 0f, EntranceTimeline.EXPAND_MS, Easing.HOUSE)
        }
    }

    /** Writes the frame at [t] into [out]. Allocation free. */
    fun fill(out: BubbleScene, t: Double) {
        out.phase = phase
        out.compact = compact.value(t).coerceIn(0f, 1f)
        out.edge = edge.value(t)
        out.glow = glow.value(t).coerceIn(0f, 1f)
        out.glowElapsed = if (glowSince.isNaN()) -1.0 else maxOf(t - glowSince, 0.0)
        out.waveAlpha = waveLive.value(t).coerceIn(0f, 1f)
        wave.heights(t, out.heights)
        out.cancelE = cancel.value(t).coerceIn(0f, BubbleLayout.MAX_E)
        out.bubbleT = if (hasApp) bubble.value(t).coerceIn(0f, 1f) else 0f
        out.iconMix = iconSwap.value(t).coerceIn(0f, 1f)
        out.toast = toast
        out.toastE = if (toast != null) toastE.value(t).coerceIn(0f, BubbleLayout.MAX_E) else 0f
        out.toastHeld = toastHeld
        val pulse = if (pulseSince.isNaN()) 1f else GlowMath.pulseOpacity(t - pulseSince)
        out.logoAlpha = dim.value(t) * pulse
    }

    /** The extents the window has to hold once everything has settled (PLAN 7.1: grow before animating). */
    fun want(): BubbleLayout.Want = BubbleLayout.Want(
        compact = if (phase == UiPhase.RECORDING) 1f else 0f,
        cancel = phase != UiPhase.IDLE,
        app = hasApp && phase != UiPhase.IDLE,
        toastW = toast?.width ?: 0f,
    )

    /** The toast is out, on its way, or waiting to tuck back in. */
    fun toastShowing(t: Double): Boolean =
        toast != null && (!toastUntil.isNaN() || toastE.isActive(t) || toastE.value(t) > 0.003f)

    /** `true` while any frame-by-frame animation runs at [t]. IDLE with nothing moving is false (no timers then). */
    fun isAnimating(t: Double): Boolean {
        if (phase != UiPhase.IDLE) return true // waveform, pulse or glow spin
        if (compact.isActive(t) || edge.isActive(t) || dim.isActive(t) || waveLive.isActive(t) || glow.isActive(t) || bubble.isActive(t) || iconSwap.isActive(t)) return true
        if (cancel.isActive(t) || toastE.isActive(t)) return true
        return wave.isLive(t)
    }

    /** `true` while the footprint changes (expand, shrink, cancel bud, app bubble, toast). */
    fun isResizing(t: Double): Boolean =
        compact.isActive(t) || cancel.isActive(t) || bubble.isActive(t) || toastE.isActive(t)

    /** When the bubble must next be woken without a frame (the toast hold running out), or NaN. */
    fun nextWakeAt(): Double = if (toastHeld) Double.NaN else toastUntil

    /** Snap every track to its final value (static renders and tests). */
    fun settle() {
        for (tr in arrayOf(compact, edge, dim, waveLive, glow, bubble, iconSwap)) tr.snap(tr.target)
        cancel.snap(cancel.target)
        toastE.snap(toastE.target)
    }

    companion object {
        const val NO_TOAST = Long.MIN_VALUE

        /** Pointer leaving an error toast: it stays at least this much longer. */
        const val TOAST_LINGER_MS = 1200.0
    }
}
