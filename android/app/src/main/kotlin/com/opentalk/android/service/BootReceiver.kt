package com.opentalk.android.service

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.opentalk.android.access.OpenTalkAccessibilityService
import com.opentalk.android.model.BubblePrefs
import com.opentalk.android.util.OtLog

/**
 * Starts the bubble service after boot in `specialUse`-only mode (Android 15 forbids a boot receiver starting a
 * microphone-type service) when the user asked for it. The first dictation after boot then relies on the promotion
 * ladder of PLAN 12.3.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = try {
            BubbleServiceDeps.get(context).config.snapshot().bubble
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "config unreadable at boot", e)
            return
        }
        if (!shouldStart(prefs, Settings.canDrawOverlays(context), isAccessibilityEnabled(context))) return
        try {
            ContextCompat.startForegroundService(context, Intent(context, BubbleService::class.java))
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "bubble service start refused at boot", e)
        }
    }

    private fun isAccessibilityEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val ours = ComponentName(context, OpenTalkAccessibilityService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == ours }
    }

    companion object {
        private const val TAG = "BootReceiver"

        /** `bubble.enabled && bubble.startOnBoot && (overlay permission || accessibility enabled)` (PLAN 7.5). */
        fun shouldStart(prefs: BubblePrefs, canDrawOverlays: Boolean, accessibilityEnabled: Boolean): Boolean =
            prefs.enabled && prefs.startOnBoot && (canDrawOverlays || accessibilityEnabled)
    }
}
