package com.opentalk.android.access

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import com.opentalk.android.api.ClipboardWriter
import com.opentalk.android.util.OtLog

/**
 * `ClipboardManager` writer (PLAN 8.3 step 7). Sensitive clips carry `ClipDescription.EXTRA_IS_SENSITIVE` so the
 * system hides the content in its clipboard preview; the same string key is set below API 33, where it is ignored.
 * The clip label is a constant: the dictated text is never part of anything but the clip data itself.
 */
class AndroidClipboard(context: Context) : ClipboardWriter {
    private val appContext: Context = context.applicationContext ?: context

    override fun setText(text: String, sensitive: Boolean): Boolean = try {
        val manager = appContext.getSystemService(ClipboardManager::class.java)
        if (manager == null) {
            false
        } else {
            val clip = ClipData.newPlainText(CLIP_LABEL, text)
            if (sensitive) {
                clip.description.extras = PersistableBundle().apply { putBoolean(EXTRA_IS_SENSITIVE, true) }
            }
            manager.setPrimaryClip(clip)
            true
        }
    } catch (e: RuntimeException) {
        OtLog.w(TAG, "clipboard write failed", e)
        false
    }

    private var pendingClear: Runnable? = null
    private var pendingListener: ClipboardManager.OnPrimaryClipChangedListener? = null

    @Synchronized
    override fun clearOwn() {
        val manager = appContext.getSystemService(ClipboardManager::class.java) ?: return
        // A clear that is replaced must take its listener with it, or it stays registered for the life of the process.
        pendingClear?.let(handler::removeCallbacks)
        pendingListener?.let {
            try {
                manager.removePrimaryClipChangedListener(it)
            } catch (e: RuntimeException) {
                OtLog.w(TAG, "clipboard listener removal failed", e)
            }
        }
        pendingClear = null
        pendingListener = null
        // The clip cannot be read back (a background app gets null since API 29), so a change made by anyone else after
        // this call is detected with a listener, and then the clip is left alone.
        var foreign = false
        val listener = ClipboardManager.OnPrimaryClipChangedListener { foreign = true }
        val clear = Runnable {
            try {
                synchronized(this@AndroidClipboard) {
                    if (pendingListener === listener) {
                        pendingClear = null
                        pendingListener = null
                    }
                }
                manager.removePrimaryClipChangedListener(listener)
                if (!foreign) manager.clearPrimaryClip()
            } catch (e: RuntimeException) {
                OtLog.w(TAG, "clipboard clear failed", e)
            }
        }
        try {
            manager.addPrimaryClipChangedListener(listener)
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "clipboard listener refused", e)
            return
        }
        pendingClear = clear
        pendingListener = listener
        handler.postDelayed(clear, CLEAR_DELAY_MS)
    }

    private val handler by lazy { Handler(Looper.getMainLooper()) }

    companion object {
        /** Long enough for the target app to read the clip after the paste action returned. */
        const val CLEAR_DELAY_MS = 2_000L

        /** Value of `ClipDescription.EXTRA_IS_SENSITIVE` (API 33); spelled out so older releases get the same key. */
        const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"
        private const val CLIP_LABEL = "OpenTalk"
        private const val TAG = "OtAccess"
    }
}
