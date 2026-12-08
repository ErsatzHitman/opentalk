package com.opentalk.android.spike

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import androidx.core.app.ServiceCompat
import com.opentalk.android.R
import com.opentalk.android.access.AccessibilityBridge
import kotlin.concurrent.thread

/**
 * Spike foreground service (S1 / S2). It starts as `specialUse` and promotes itself to `specialUse|microphone` from
 * the context named in the intent action, then runs the 2 s zero-fill probe. It also owns the two overlay variants
 * (application overlay and accessibility overlay) whose buttons run the same actions from an overlay tap.
 */
class SpikeService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var overlay: View? = null
    private var overlayManager: WindowManager? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        current = this
    }

    /**
     * Promotion requested by [SpikeBootstrapActivity] exactly like the production `MicBootstrapActivity` does it: a direct
     * call from the activity's own `onCreate` / `onResume` (not an intent that arrives after the activity is gone).
     */
    fun promoteFromBootstrap() = promote("bootstrap-activity")

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        SpikeLog.log("service onStartCommand action=${action ?: "null"} sdk=${android.os.Build.VERSION.SDK_INT}")
        // Every start through startForegroundService must reach startForeground within 5 s.
        enterSpecialUse()
        when (action) {
            ACTION_START_SPECIAL, null -> Unit
            ACTION_PROMOTE_FROM_ACTIVITY -> promote("activity")
            ACTION_PROMOTE_FROM_NOTIFICATION -> promote("notification-action")
            ACTION_PROMOTE_FROM_TILE -> promote("tile")
            ACTION_PROMOTE_FROM_BOOTSTRAP -> promote("bootstrap-activity")
            ACTION_SHOW_OVERLAY_APP -> showOverlay(accessibility = false)
            ACTION_SHOW_OVERLAY_A11Y -> showOverlay(accessibility = true)
            ACTION_HIDE_OVERLAY -> hideOverlay()
            ACTION_PROBE -> probeAsync("manual")
            ACTION_BOOTSTRAP_TEST -> {
                val delay = intent.getLongExtra(EXTRA_DELAY_MS, 0)
                val focusable = intent.getBooleanExtra(SpikeBootstrapActivity.EXTRA_FOCUSABLE, false)
                main.postDelayed({ bootstrapTest(focusable) }, delay)
            }
            ACTION_DUMP_SET_TEXT -> {
                val delay = intent.getLongExtra(EXTRA_DELAY_MS, 0)
                main.postDelayed({ thread(name = "spike-dump") { SpikeProbe.dumpFocusAndSetText("delayed") } }, delay)
            }
            ACTION_STOP -> {
                hideOverlay()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (current === this) current = null
        hideOverlay()
        SpikeLog.log("service destroyed")
        super.onDestroy()
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Spike", NotificationManager.IMPORTANCE_LOW))
        val promote = PendingIntent.getForegroundService(
            this, 1, Intent(this, SpikeService::class.java).setAction(ACTION_PROMOTE_FROM_NOTIFICATION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("OpenTalk spike")
            .setContentText("Tap the action to promote to microphone")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Promote mic", promote).build())
            .build()
    }

    private fun enterSpecialUse() {
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } catch (e: RuntimeException) {
            SpikeLog.log("startForeground(specialUse) threw ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** S1a/b: `startForeground` with the microphone type, then the zero-fill probe. */
    private fun promote(source: String) {
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
            SpikeLog.log("promote[$source]: startForeground(specialUse|microphone) returned normally")
        } catch (e: RuntimeException) {
            // ForegroundServiceStartNotAllowedException (API 31+) or SecurityException (RECORD_AUDIO missing, API 34+)
            SpikeLog.log("promote[$source]: THREW ${e.javaClass.simpleName}: ${e.message}")
        }
        probeAsync(source)
    }

    private fun probeAsync(label: String) {
        thread(name = "spike-probe") { SpikeProbe.recordProbe(applicationContext, label) }
    }

    /** S1e: does a (non-)focusable activity keep the other app's input focus and IME? */
    private fun bootstrapTest(focusable: Boolean) {
        val name = if (focusable) "normal-translucent" else "non-focusable-1x1"
        SpikeLog.log("bootstrap[$name] before: ${SpikeProbe.focusSnapshot()}")
        startActivity(
            Intent(this, SpikeBootstrapActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(SpikeBootstrapActivity.EXTRA_FOCUSABLE, focusable),
        )
        main.postDelayed({ SpikeLog.log("bootstrap[$name] +150 ms: ${SpikeProbe.focusSnapshot()}") }, 150)
        main.postDelayed({ SpikeLog.log("bootstrap[$name] +1500 ms: ${SpikeProbe.focusSnapshot()}") }, 1_500)
    }

    private fun showOverlay(accessibility: Boolean) {
        hideOverlay()
        val ctx: Context? = if (accessibility) AccessibilityBridge.service() else this
        if (ctx == null) {
            SpikeLog.log("overlay: accessibility service is not connected")
            return
        }
        if (!accessibility && !Settings.canDrawOverlays(this)) {
            SpikeLog.log("overlay: 'Display over other apps' is not granted")
            return
        }
        val type = if (accessibility) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val variant = if (accessibility) "a11y-overlay" else "app-overlay"
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xCC202020.toInt())
            addView(button(ctx, "PROMOTE ($variant)") { promote("overlay-tap:$variant") })
            addView(button(ctx, "PROBE 2 s") { probeAsync("overlay-tap:$variant") })
            addView(button(ctx, "BOOT non-focusable") { bootstrapTest(focusable = false) })
            addView(button(ctx, "BOOT normal") { bootstrapTest(focusable = true) })
            addView(button(ctx, "DUMP + SET_TEXT") { thread(name = "spike-dump") { SpikeProbe.dumpFocusAndSetText("overlay-tap:$variant") } })
            addView(button(ctx, "CLOSE") { hideOverlay() })
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 320
        }
        val wm = ctx.getSystemService(WindowManager::class.java)
        try {
            wm.addView(box, lp)
            overlay = box
            overlayManager = wm
            SpikeLog.log("overlay[$variant] added")
        } catch (e: RuntimeException) {
            SpikeLog.log("overlay[$variant] addView threw ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun button(ctx: Context, label: String, onClick: () -> Unit) = Button(ctx).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun hideOverlay() {
        val v = overlay ?: return
        try { overlayManager?.removeView(v) } catch (_: RuntimeException) { }
        overlay = null
        overlayManager = null
    }

    companion object {
        /** The running spike service, for [SpikeBootstrapActivity] (same process). */
        @Volatile
        var current: SpikeService? = null
            private set

        const val ACTION_START_SPECIAL = "com.opentalk.android.spike.START_SPECIAL"
        const val ACTION_PROMOTE_FROM_ACTIVITY = "com.opentalk.android.spike.PROMOTE_ACTIVITY"
        const val ACTION_PROMOTE_FROM_NOTIFICATION = "com.opentalk.android.spike.PROMOTE_NOTIFICATION"
        const val ACTION_PROMOTE_FROM_TILE = "com.opentalk.android.spike.PROMOTE_TILE"
        const val ACTION_PROMOTE_FROM_BOOTSTRAP = "com.opentalk.android.spike.PROMOTE_BOOTSTRAP"
        const val ACTION_SHOW_OVERLAY_APP = "com.opentalk.android.spike.OVERLAY_APP"
        const val ACTION_SHOW_OVERLAY_A11Y = "com.opentalk.android.spike.OVERLAY_A11Y"
        const val ACTION_HIDE_OVERLAY = "com.opentalk.android.spike.OVERLAY_HIDE"
        const val ACTION_PROBE = "com.opentalk.android.spike.PROBE"
        const val ACTION_BOOTSTRAP_TEST = "com.opentalk.android.spike.BOOTSTRAP_TEST"
        const val ACTION_DUMP_SET_TEXT = "com.opentalk.android.spike.DUMP_SET_TEXT"
        const val ACTION_STOP = "com.opentalk.android.spike.STOP"
        const val EXTRA_DELAY_MS = "delay_ms"

        private const val CHANNEL_ID = "spike"
        private const val NOTIFICATION_ID = 99
    }
}
