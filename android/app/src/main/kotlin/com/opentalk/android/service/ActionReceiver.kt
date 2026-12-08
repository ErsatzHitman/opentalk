package com.opentalk.android.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.opentalk.android.util.Intents
import com.opentalk.android.util.OtLog

/**
 * Routes the notification buttons (`Intents.ACTION_*`, explicit and unexported broadcasts) to [BubbleService]. A tap on a
 * notification action is a user interaction, so it may start the foreground service (and promote the microphone type).
 */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val action = intent.action) {
            Intents.ACTION_PROMOTE_MIC -> Intents.promoteMic(context)
            Intents.ACTION_QUIT -> context.stopService(Intent(context, BubbleService::class.java))
            Intents.ACTION_TOGGLE, Intents.ACTION_CANCEL, Intents.ACTION_RETRY, Intents.ACTION_HIDE, Intents.ACTION_SHOW ->
                ContextCompat.startForegroundService(context, Intent(context, BubbleService::class.java).setAction(action))
            else -> OtLog.w(TAG, "ignored unknown action")
        }
    }

    private companion object {
        const val TAG = "ActionReceiver"
    }
}
