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
 * While the voice keyboard is on screen the process may record without the bubble's foreground service: Android binds
 * the current input method with the capabilities of the app in front, so a visible keyboard has microphone access.
 */
class ImeMicForeground(private val context: Context) : MicForeground {
    fun granted(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override suspend fun ensure(): MicEnsureResult = if (granted()) MicEnsureResult.READY else MicEnsureResult.NO_PERMISSION

    override fun invalidate() {}

    override fun release() {}
}
