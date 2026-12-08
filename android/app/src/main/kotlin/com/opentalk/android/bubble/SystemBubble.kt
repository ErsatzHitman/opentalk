package com.opentalk.android.bubble

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import androidx.core.content.LocusIdCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.opentalk.android.R
import com.opentalk.android.ui.DictateBubbleActivity
import com.opentalk.android.ui.SystemBubbleControl
import com.opentalk.android.util.OtLog

/**
 * The "Android bubble": Android's own floating conversation bubble (the one messaging apps use), opened on the
 * dictation panel ([DictateBubbleActivity]). Android draws and moves it, so it needs neither "Display over other apps"
 * nor accessibility — no restricted setting, even for an APK installed from a file. It needs notifications and the
 * per-app "Bubbles" setting, which are ordinary switches. Android 11+.
 */
class SystemBubble(private val context: Context) : SystemBubbleControl {
    private val prefs get() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val nm get() = NotificationManagerCompat.from(context)

    override val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    override fun isOn(): Boolean = supported && prefs.getBoolean(KEY_ON, false)

    /** Notifications are allowed and the user lets OpenTalk bubble ("All" or "Selected" conversations). */
    override fun allowed(): Boolean {
        if (!supported || !notificationsAllowed()) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            when (manager.bubblePreference) {
                NotificationManager.BUBBLE_PREFERENCE_ALL -> true
                // "Selected conversations": only when the user picked this one
                NotificationManager.BUBBLE_PREFERENCE_SELECTED -> manager.getNotificationChannel(CHANNEL, SHORTCUT_ID)?.canBubble() == true
                else -> false
            }
        } else {
            @Suppress("DEPRECATION")
            manager.areBubblesAllowed()
        }
    }

    override fun turnOn(): Boolean {
        if (!supported) return false
        prefs.edit().putBoolean(KEY_ON, true).apply()
        post()
        return allowed()
    }

    override fun turnOff() {
        prefs.edit().putBoolean(KEY_ON, false).apply()
        nm.cancel(NOTIFICATION_ID)
    }

    override fun sync() {
        if (!isOn() || !allowed()) return
        val shown = try {
            nm.activeNotifications.firstOrNull { it.id == NOTIFICATION_ID }
        } catch (e: RuntimeException) {
            null
        }
        if (shown == null || shown.notification.flags and android.app.Notification.FLAG_BUBBLE == 0) post()
    }

    /** Posts (or refreshes) the bubble notification when the bubble is on; called at app start and after boot. */
    fun repostIfOn() {
        if (isOn()) post()
    }

    override fun settingsIntent(): Intent =
        if (!notificationsAllowed()) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            Intent(Settings.ACTION_APP_NOTIFICATION_BUBBLE_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }

    private fun notificationsAllowed(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return nm.areNotificationsEnabled()
    }

    private fun post() {
        ensureChannel()
        val me = Person.Builder().setName(context.getString(R.string.app_name)).setKey(PERSON_KEY).setImportant(true)
            .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher)).build()
        val open = Intent(context, DictateBubbleActivity::class.java).setAction(Intent.ACTION_VIEW)
        val shortcut = ShortcutInfoCompat.Builder(context, SHORTCUT_ID)
            .setShortLabel(context.getString(R.string.sb_shortcut))
            .setLongLived(true)
            .setPerson(me)
            .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
            .setIntent(open)
            .setLocusId(LocusIdCompat(SHORTCUT_ID))
            .build()
        try {
            ShortcutManagerCompat.pushDynamicShortcut(context, shortcut)
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "shortcut refused", e)
        }
        // Bubbles need a mutable intent: Android adds the bubble's own extras to it.
        val pending = PendingIntent.getActivity(
            context, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0),
        )
        val bubble = NotificationCompat.BubbleMetadata.Builder(pending, IconCompat.createWithResource(context, R.mipmap.ic_launcher))
            .setDesiredHeightResId(R.dimen.sb_height)
            .setSuppressNotification(true)
            .build()
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(R.string.sb_message))
            .setStyle(
                NotificationCompat.MessagingStyle(me).addMessage(context.getString(R.string.sb_message), System.currentTimeMillis(), me),
            )
            .setShortcutId(SHORTCUT_ID)
            .setLocusId(LocusIdCompat(SHORTCUT_ID))
            .addPerson(me)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(pending)
            .setBubbleMetadata(bubble)
            .setSilent(true)
            .setShowWhen(false)
            .build()
        if (notificationsAllowed()) {
            try {
                nm.notify(NOTIFICATION_ID, notification)
            } catch (e: SecurityException) {
                OtLog.w(TAG, "bubble notification refused", e)
            }
        }
    }

    private fun ensureChannel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.sb_channel), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = context.getString(R.string.sb_channel_desc)
                setAllowBubbles(true)
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )
    }

    companion object {
        const val CHANNEL = "dictate_bubble"
        const val NOTIFICATION_ID = 4101
        const val SHORTCUT_ID = "opentalk_dictate"
        private const val PERSON_KEY = "opentalk"
        private const val PREFS = "system_bubble"
        private const val KEY_ON = "on"
        private const val TAG = "SystemBubble"
    }
}
