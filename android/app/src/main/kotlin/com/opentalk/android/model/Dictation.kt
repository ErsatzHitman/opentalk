package com.opentalk.android.model

enum class UiPhase { IDLE, PREPARING, RECORDING, THINKING }

sealed interface ToastKind {
    data object Copied : ToastKind
    data class Error(val canRetry: Boolean) : ToastKind
}

/** What tapping an ERROR toast does (Retry arrow toasts use [Retry]). */
sealed interface ToastAction {
    data object Retry : ToastAction

    /** Opens MainActivity at a `Routes` constant (P6 executes it through `Intents.openRoute`). */
    data class OpenRoute(val route: String) : ToastAction
}

/** Copied holds 1600 ms, Error 4000 ms. */
data class Toast(
    val id: Long,
    val kind: ToastKind,
    val title: String,
    val detail: String?,
    val holdMs: Long,
    val action: ToastAction? = null,
)

data class TargetApp(val packageName: String, val label: String?, val hasEditable: Boolean, val isSensitive: Boolean)

data class DictationUiState(
    val phase: UiPhase = UiPhase.IDLE,
    val toast: Toast? = null,
    val canRetry: Boolean = false,
    val target: TargetApp? = null,
    val micLive: Boolean = false,
    val elapsedMs: Long = 0,
)

/** Port of machine.rs inputs; Arming / hold / hotkey omitted. */
sealed interface Input {
    data object BubbleTap : Input
    data object CancelTap : Input
    data object Toggle : Input
    data object Start : Input
    data object Stop : Input
    data object Cancel : Input
    data object CapTimer : Input
    data object JobDone : Input
    data object StartFailed : Input
    data object RetryStart : Input

    /** The OS zero-filled the recorder (section 12.3); RECORDING -> IDLE. */
    data object CaptureSilenced : Input

    /** The on-device LIVE recognizer ended the utterance itself (silence endpoint); RECORDING -> THINKING. */
    data object EngineFinished : Input
}

/** What the RetrySlot currently holds (entryId = the FAILED / DISCARDED history row it belongs to). */
data class RetryInfo(val entryId: Long?, val discarded: Boolean)

/** 0..1 desktop `bar_level`, safe to call from any thread. */
fun interface LevelSource {
    fun current(): Float
}

/** Android-only mic outcome of `MicForeground.ensure()`. */
enum class MicEnsureResult { READY, NEEDS_APP_OPEN, NO_PERMISSION }
