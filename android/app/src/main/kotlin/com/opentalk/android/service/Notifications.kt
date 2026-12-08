package com.opentalk.android.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.opentalk.android.R
import com.opentalk.android.model.UiPhase
import com.opentalk.android.util.Intents
import com.opentalk.android.util.Routes
import com.opentalk.android.util.Sdk

/**
 * Notification channels and builders (PLAN 7.5). The ongoing notification of the foreground service lives on the low
 * importance `bubble` channel; short notices (the route fallback of a tapped toast, the microphone hint) use the
 * `alert` channel. Nothing the user dictated ever appears in a notification.
 */
object Notifications {
    const val CHANNEL_BUBBLE = "bubble"
    const val CHANNEL_ALERT = "alert"
    const val ID_FOREGROUND = 1
    const val ID_ROUTE_FALLBACK = 2
    const val ID_ENABLE_MIC = 3

    /** One button of the ongoing notification. */
    enum class Act(@StringRes val label: Int, val action: String?) {
        ENABLE_MIC(R.string.notif_action_enable_mic, Intents.ACTION_PROMOTE_MIC),
        START(R.string.notif_action_start, Intents.ACTION_TOGGLE),
        STOP(R.string.notif_action_stop, Intents.ACTION_TOGGLE),
        CANCEL(R.string.notif_action_cancel, Intents.ACTION_CANCEL),
        RETRY(R.string.notif_action_retry, Intents.ACTION_RETRY),
        HIDE(R.string.notif_action_hide, Intents.ACTION_HIDE),
        SHOW(R.string.notif_action_show, Intents.ACTION_SHOW),
        SETTINGS(R.string.notif_action_settings, null),
        QUIT(R.string.notif_action_quit, Intents.ACTION_QUIT),
    }

    /** Everything the ongoing notification depends on. */
    data class State(
        val phase: UiPhase = UiPhase.IDLE,
        val canRetry: Boolean = false,
        val micPromoted: Boolean = false,
        val bubbleVisible: Boolean = true,
        /** Neither the accessibility host nor the overlay permission is available. */
        val noHost: Boolean = false,
    )

    /**
     * The buttons in priority order. The system shows the first three, so the microphone promotion comes first while it is
     * missing, then what the current phase needs.
     */
    fun actionsFor(s: State): List<Act> {
        val out = ArrayList<Act>(7)
        if (!s.micPromoted) out += Act.ENABLE_MIC
        when (s.phase) {
            UiPhase.IDLE -> out += Act.START
            UiPhase.PREPARING, UiPhase.RECORDING -> {
                out += Act.STOP
                out += Act.CANCEL
            }
            UiPhase.THINKING -> out += Act.CANCEL
        }
        if (s.canRetry && s.phase == UiPhase.IDLE) out += Act.RETRY
        out += if (s.bubbleVisible) Act.HIDE else Act.SHOW
        out += Act.SETTINGS
        out += Act.QUIT
        return out
    }

    @StringRes
    fun textFor(s: State): Int = when {
        s.phase == UiPhase.RECORDING || s.phase == UiPhase.PREPARING -> R.string.notif_text_recording
        s.phase == UiPhase.THINKING -> R.string.notif_text_thinking
        s.noHost -> R.string.notif_text_no_host
        !s.micPromoted -> R.string.notif_text_enable_mic
        !s.bubbleVisible -> R.string.notif_text_hidden
        else -> R.string.notif_text_idle
    }

    /** Creates both channels (idempotent). */
    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_BUBBLE, ctx.getString(R.string.notif_channel_bubble_name), NotificationManager.IMPORTANCE_LOW).apply {
                description = ctx.getString(R.string.notif_channel_bubble_description)
                setShowBadge(false)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERT, ctx.getString(R.string.notif_channel_alert_name), NotificationManager.IMPORTANCE_HIGH).apply {
                description = ctx.getString(R.string.notif_channel_alert_description)
                setShowBadge(false)
            },
        )
    }

    /** The ongoing foreground-service notification. Its action intents are explicit and immutable. */
    fun build(ctx: Context, s: State): Notification {
        val b = NotificationCompat.Builder(ctx, CHANNEL_BUBBLE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(ctx.getString(R.string.app_name))
            .setContentText(ctx.getString(textFor(s)))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openRoute(ctx, Routes.HOME, REQ_OPEN_HOME))
        for (act in actionsFor(s)) {
            b.addAction(0, label(ctx, act, s), pendingFor(ctx, act))
        }
        return b.build()
    }

    private fun label(ctx: Context, act: Act, s: State): CharSequence = ctx.getString(act.label)

    private fun pendingFor(ctx: Context, act: Act): PendingIntent {
        if (act == Act.SETTINGS) return openRoute(ctx, Routes.PREFS, REQ_BASE + act.ordinal)
        val intent = Intent(ctx, ActionReceiver::class.java).setAction(act.action)
        return PendingIntent.getBroadcast(ctx, REQ_BASE + act.ordinal, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun openRoute(ctx: Context, route: String, request: Int): PendingIntent =
        PendingIntent.getActivity(ctx, request, Intents.openRouteIntent(ctx, route), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** Replaces the ongoing notification. No-op when notifications are not permitted (the service itself keeps running). */
    fun update(ctx: Context, s: State) {
        notifyIfAllowed(ctx, ID_FOREGROUND, build(ctx, s))
    }

    /** "Tap to open": the stand-in for a toast deep link when Android refuses the background activity start. */
    fun postRouteFallback(ctx: Context, title: String, route: String) {
        ensureChannels(ctx)
        val n = NotificationCompat.Builder(ctx, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(ctx.getString(R.string.notif_alert_open_hint))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(openRoute(ctx, route, REQ_FALLBACK))
            .build()
        notifyIfAllowed(ctx, ID_ROUTE_FALLBACK, n)
    }

    /** The one-per-boot heads-up that every promotion path was refused (PLAN 12.3 R3). */
    fun postEnableMicHint(ctx: Context) {
        ensureChannels(ctx)
        val n = NotificationCompat.Builder(ctx, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(ctx.getString(R.string.notif_alert_mic_title))
            .setContentText(ctx.getString(R.string.notif_alert_mic_text))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(openRoute(ctx, Routes.HOME, REQ_MIC_HINT))
            .addAction(0, ctx.getString(R.string.notif_action_enable_mic), pendingFor(ctx, Act.ENABLE_MIC))
            .build()
        notifyIfAllowed(ctx, ID_ENABLE_MIC, n)
    }

    fun cancel(ctx: Context, id: Int) {
        ctx.getSystemService(NotificationManager::class.java).cancel(id)
    }

    // POST_NOTIFICATIONS is only read on API 33+ (the Sdk check short-circuits below that); the permission is checked at runtime.
    @SuppressLint("MissingPermission", "InlinedApi")
    private fun notifyIfAllowed(ctx: Context, id: Int, n: Notification) {
        // POST_NOTIFICATIONS is a runtime permission from API 33; without it notify() is dropped, so skip it quietly.
        val allowed = Sdk.int < 33 || ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (allowed) ctx.getSystemService(NotificationManager::class.java).notify(id, n)
    }

    private const val REQ_BASE = 100
    private const val REQ_OPEN_HOME = 90
    private const val REQ_FALLBACK = 91
    private const val REQ_MIC_HINT = 92
}
