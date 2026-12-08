package com.opentalk.android.bubble

import android.content.Context
import com.opentalk.android.api.DictationController
import com.opentalk.android.model.Toast
import com.opentalk.android.model.ToastAction
import com.opentalk.android.model.ToastKind
import com.opentalk.android.util.Intents
import com.opentalk.android.util.OtLog

/**
 * Executes a tapped error toast (PLAN 6.5): `Retry` retries the last dictation, `OpenRoute` opens `MainActivity` at the
 * route through [Intents.openRoute]; when the background activity start is not allowed (no overlay window) or Android
 * refuses it, [fallback] posts a notification whose `PendingIntent` opens the same route. A toast with no action retries
 * when it shows the retry arrow and is otherwise just dismissed. The tapped toast is always dismissed.
 */
class ToastActions(
    private val context: Context,
    private val controller: DictationController,
    private val backgroundStartAllowed: () -> Boolean,
    private val fallback: (title: String, route: String) -> Unit,
    private val open: (Context, String) -> Unit = Intents::openRoute,
) {
    fun perform(toast: Toast) {
        val action = toast.action ?: if ((toast.kind as? ToastKind.Error)?.canRetry == true) ToastAction.Retry else null
        when (action) {
            ToastAction.Retry -> controller.retryLast()
            is ToastAction.OpenRoute -> openRoute(toast.title, action.route)
            null -> Unit
        }
        controller.dismissToast(toast.id)
    }

    private fun openRoute(title: String, route: String) {
        if (!backgroundStartAllowed()) {
            fallback(title, route)
            return
        }
        try {
            open(context, route)
        } catch (e: RuntimeException) {
            // ActivityNotFoundException, SecurityException, BackgroundActivityStartNotAllowed on newer releases
            OtLog.w(TAG, "background activity start refused, posting a notification", e)
            fallback(title, route)
        }
    }

    private companion object {
        const val TAG = "ToastActions"
    }
}
