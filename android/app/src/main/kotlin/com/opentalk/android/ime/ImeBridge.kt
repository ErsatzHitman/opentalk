package com.opentalk.android.ime

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.core.content.ContextCompat
import com.opentalk.android.api.MicForeground
import com.opentalk.android.model.MicEnsureResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The voice keyboard currently on screen, if any. Written on the main thread by [VoiceKeyboardService]. */
object ImeBridge : KeyboardTarget {
    @Volatile
    internal var session: Session? = null

    /** The voice keyboard is the current input method (Android keeps its service alive while it is selected). */
    @Volatile
    internal var current: Boolean = false

    /** A dictation that could not be typed (the field was not in front); the keyboard types it when it returns. */
    @Volatile
    private var pending: Pair<String, Long>? = null

    /** What the service exposes while its input view is shown. */
    interface Session {
        val editorInfo: EditorInfo?
        fun commitText(text: String): Boolean
    }

    override fun isActive(): Boolean {
        val s = session ?: return false
        return !isPassword(s.editorInfo)
    }

    override suspend fun commit(text: String): Boolean = withContext(Dispatchers.Main) { session?.commitText(text) ?: false }

    override fun packageName(): String? = session?.editorInfo?.packageName

    override fun isCurrent(): Boolean = current

    override fun stash(text: String, nowMs: Long) {
        pending = text to nowMs
    }

    /** The stashed text if it is recent (a stale one is dropped rather than typed into some later field). */
    fun takePending(nowMs: Long): String? {
        val p = pending ?: return null
        pending = null
        return p.first.takeIf { nowMs - p.second in 0..PENDING_TTL_MS }
    }

    const val PENDING_TTL_MS = 60_000L

    /** Password fields are never typed into by dictation (the desktop copies instead). */
    fun isPassword(info: EditorInfo?): Boolean {
        val type = info?.inputType ?: return false
        val variation = type and InputType.TYPE_MASK_VARIATION
        return when (type and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }
}

/**
 * While an OpenTalk window is on screen (the voice keyboard, the Android bubble's panel) the process may record without
 * the bubble's foreground service: Android binds the current input method with the capabilities of the app in front,
 * and a visible activity is in the foreground itself.
 */
class VisibleUiMicForeground(private val context: Context) : MicForeground {
    fun granted(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override suspend fun ensure(): MicEnsureResult = if (granted()) MicEnsureResult.READY else MicEnsureResult.NO_PERMISSION

    override fun invalidate() {}

    override fun release() {}
}
