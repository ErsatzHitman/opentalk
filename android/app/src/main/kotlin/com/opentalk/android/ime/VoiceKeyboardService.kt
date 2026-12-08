package com.opentalk.android.ime

import android.inputmethodservice.InputMethodService
import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.opentalk.android.OpenTalkApp
import com.opentalk.android.engine.MicForegroundHolder
import com.opentalk.android.model.Input
import com.opentalk.android.model.UiPhase
import com.opentalk.android.util.Intents
import com.opentalk.android.util.OtLog
import com.opentalk.android.util.Routes

/**
 * The OpenTalk voice keyboard: a regular Android input method with one big microphone button. It is the way to
 * dictate that needs no special access — Android does not put keyboards behind "restricted settings", so it works
 * for an app installed from an APK file without "Allow restricted settings" — and it types the text itself, so it
 * needs no accessibility service either. It drives the same dictation controller as the bubble.
 */
class VoiceKeyboardService : InputMethodService(), LifecycleOwner, SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    private val micForeground by lazy { VisibleUiMicForeground(applicationContext) }

    /** A dictation was started from this keyboard (its window must not be left recording when it hides). */
    private var startedHere = false

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry

    private val graph get() = (application as OpenTalkApp).graph

    private val session = object : ImeBridge.Session {
        override val editorInfo: EditorInfo? get() = currentInputEditorInfo
        override fun commitText(text: String): Boolean = currentInputConnection?.commitText(text, 1) ?: false
    }

    override fun onCreate() {
        super.onCreate()
        savedState.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        ImeBridge.current = true
    }

    override fun onCreateInputView(): View {
        // Compose looks for its lifecycle and saved-state owners up the view tree: the keyboard window has none.
        window.window?.decorView?.let {
            it.setViewTreeLifecycleOwner(this)
            it.setViewTreeSavedStateRegistryOwner(this)
        }
        return ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                VoiceKeyboard(
                    controller = graph.controller,
                    config = graph.config,
                    micGranted = { micForeground.granted() },
                    actions = KeyboardActions(
                        onMic = ::onMic,
                        onCancel = { graph.controller.dispatch(Input.Cancel) },
                        onDelete = ::deleteBackward,
                        onSpace = { session.commitText(" ") },
                        onEnter = ::enter,
                        onSwitchKeyboard = ::switchKeyboard,
                        onPickKeyboard = ::pickKeyboard,
                        onOpenApp = { openApp(Routes.HOME) },
                    ),
                )
            }
        }
    }

    /** Full-screen "extract" mode would hide the app behind a text box; the voice keyboard never needs it. */
    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        ImeBridge.session = session
        MicForegroundHolder.visibleUi = micForeground
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        // A dictation from the Android bubble's panel finished while no field was in front: type it now.
        if (!ImeBridge.isPassword(info)) ImeBridge.takePending(System.currentTimeMillis())?.let { session.commitText(it) }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        if (ImeBridge.session === session) ImeBridge.session = null
        if (MicForegroundHolder.visibleUi === micForeground) MicForegroundHolder.visibleUi = null
        // Android withdraws the microphone with the keyboard window: finish the dictation now (the text is then copied).
        if (startedHere && graph.controller.state.value.phase == UiPhase.RECORDING) graph.controller.dispatch(Input.Stop)
        startedHere = false
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        super.onFinishInputView(finishingInput)
    }

    override fun onDestroy() {
        if (ImeBridge.session === session) ImeBridge.session = null
        if (MicForegroundHolder.visibleUi === micForeground) MicForegroundHolder.visibleUi = null
        ImeBridge.current = false
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }

    private fun onMic() {
        if (!micForeground.granted()) {
            openApp(Routes.ONBOARDING) // Android asks for the microphone only from an activity
            return
        }
        if (graph.controller.state.value.phase == UiPhase.IDLE) startedHere = true
        graph.controller.dispatch(Input.Toggle)
    }

    private fun deleteBackward() {
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
        }
    }

    private fun enter() {
        val info = currentInputEditorInfo
        val action = info?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
        val noEnterAction = (info?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0
        val multiLine = (info?.inputType ?: 0) and android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0
        if (!multiLine && !noEnterAction && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
            currentInputConnection?.performEditorAction(action)
        } else {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        }
    }

    /** Back to the keyboard the user had before; the system picker when Android knows none. */
    private fun switchKeyboard() {
        val switched = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) switchToPreviousInputMethod() else false
        if (!switched) pickKeyboard()
    }

    private fun pickKeyboard() {
        getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
    }

    private fun openApp(route: String) {
        try {
            Intents.openRoute(this, route)
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "could not open the app", e)
        }
    }

    private companion object {
        const val TAG = "VoiceKeyboard"
    }
}
