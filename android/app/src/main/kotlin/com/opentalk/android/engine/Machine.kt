package com.opentalk.android.engine

import com.opentalk.android.model.Input

/** `Phase = IDLE | RECORDING | THINKING` (no Arming: hold mode is deferred). */
enum class Phase { IDLE, RECORDING, THINKING }

/** What the host must do after [Machine.step]. */
enum class Action {
    NONE,
    START_RECORDING,
    STOP_RECORDING,
    CANCEL_RECORDING,

    /** Abandon the in-flight transcription (its result is dropped). */
    CANCEL_JOB,
}

/**
 * Pure dictation state machine, port of the desktop `daemon/app/machine.rs` (PLAN 6.1). No Android, no coroutines:
 * turns an [Input] into one [Action]. `UiPhase.PREPARING` is [Phase.RECORDING] while the microphone is not live yet (the
 * controller tracks that, not the machine).
 *
 * `Start` is idempotent (only from IDLE) and `Stop` only from RECORDING. `CaptureSilenced` and `EngineFinished` are
 * ignored in every other phase: a late callback after a cancel or stop must not move the machine.
 */
class Machine {
    var phase: Phase = Phase.IDLE
        private set

    val isRecording: Boolean get() = phase == Phase.RECORDING

    /** Recording or transcribing. */
    val isBusy: Boolean get() = phase != Phase.IDLE

    fun step(input: Input): Action = when (phase) {
        Phase.IDLE -> when (input) {
            Input.BubbleTap, Input.Toggle, Input.Start -> {
                phase = Phase.RECORDING
                Action.START_RECORDING
            }
            Input.RetryStart -> {
                phase = Phase.THINKING
                Action.NONE
            }
            else -> Action.NONE
        }
        Phase.RECORDING -> when (input) {
            Input.BubbleTap, Input.Toggle, Input.CapTimer, Input.Stop, Input.EngineFinished -> {
                phase = Phase.THINKING
                Action.STOP_RECORDING
            }
            Input.CancelTap, Input.Cancel, Input.CaptureSilenced -> {
                phase = Phase.IDLE
                Action.CANCEL_RECORDING
            }
            // The recorder never came up, or there was nothing to transcribe: back to idle.
            Input.StartFailed, Input.JobDone -> {
                phase = Phase.IDLE
                Action.NONE
            }
            else -> Action.NONE
        }
        Phase.THINKING -> when (input) {
            Input.CancelTap, Input.Cancel -> {
                phase = Phase.IDLE
                Action.CANCEL_JOB
            }
            Input.JobDone -> {
                phase = Phase.IDLE
                Action.NONE
            }
            // BubbleTap, Toggle, Start, ... while transcribing are ignored: no queueing.
            else -> Action.NONE
        }
    }
}
