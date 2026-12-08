package com.opentalk.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.opentalk.android.R

/**
 * Owner of the overlay window and the foreground service (Package 6). The P0 stub only satisfies the
 * `startForegroundService` contract (a started service MUST call startForeground) and stops itself.
 */
class BubbleService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel_bubble_name), NotificationManager.IMPORTANCE_LOW),
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        stopSelf()
        return START_NOT_STICKY
    }

    companion object {
        /** Set to false when spike S1e shows a non-focusable activity steals focus or the IME (PLAN 12.3 R2). */
        const val USE_BOOTSTRAP_ACTIVITY = true

        private const val CHANNEL_ID = "bubble"
        private const val NOTIFICATION_ID = 1
    }
}
