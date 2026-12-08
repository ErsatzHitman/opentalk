package com.opentalk.android.service

import android.Manifest
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.IBinder
import android.provider.Settings
import android.service.quicksettings.TileService
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.opentalk.android.bubble.BubbleOverlay
import com.opentalk.android.bubble.OverlayActions
import com.opentalk.android.bubble.OverlayWindows
import com.opentalk.android.bubble.SnapMath
import com.opentalk.android.engine.MicForegroundHolder
import com.opentalk.android.model.DictationUiState
import com.opentalk.android.model.Input
import com.opentalk.android.model.Toast
import com.opentalk.android.model.UiPhase
import com.opentalk.android.util.Intents
import com.opentalk.android.util.OtLog
import com.opentalk.android.util.Sdk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Owner of the overlay window and the foreground service (PLAN 7.5 / 12.3).
 *
 * It starts as a `specialUse` foreground service (the only type a boot or background start may use) and upgrades to
 * `specialUse|microphone` through [promoteMic], which every promotion path funnels into: the app being visible
 * (`Intents.promoteMic`), the notification's "Enable microphone" action, the tile click, the overlay tap
 * ([MicForegroundController] R1) and [MicBootstrapActivity] (R2). It subscribes to `controller.state`, drives
 * [BubbleOverlay], keeps the notification and the Quick Settings tile in step, and registers [MicForegroundHolder].
 */
class BubbleService : Service(), MicPromoter, OverlayActions {
    private lateinit var deps: BubbleDeps
    private lateinit var scope: CoroutineScope
    private lateinit var windows: OverlayWindows
    private var overlay: BubbleOverlay? = null
    private var micController: MicForegroundController? = null
    private var observersStarted = false
    private var lastNotified: Notifications.State? = null
    private var lastTilePhase: UiPhase? = null
    private var idleStop: Job? = null

    private val promotedFlow = MutableStateFlow(false)
    override val promoted: StateFlow<Boolean> = promotedFlow

    /** Whether the service currently carries the microphone type. */
    val promotedNow: Boolean get() = promotedFlow.value

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        deps = BubbleServiceDeps.get(this)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        windows = deps.overlayWindows(applicationContext)
        Notifications.ensureChannels(this)
        current = this
        val mic = MicForegroundController(this)
        micController = mic
        MicForegroundHolder.impl = mic
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        // A foreground start must call startForeground at once. The actions below are user interactions (notification tap,
        // tile click, app in front), the contexts that may start the microphone type; everything else starts specialUse only.
        val wantMic = action == Intents.ACTION_PROMOTE_MIC || action == Intents.ACTION_TOGGLE || action == Intents.ACTION_RETRY
        val tryMic = (wantMic || promotedFlow.value) && hasMicPermission()
        val withMic = tryMic && startForegroundTyped(mic = true)
        if (!withMic && !startForegroundTyped(mic = false)) {
            stopSelf()
            return START_NOT_STICKY
        }
        promotedFlow.value = withMic
        startObservers()
        when (action) {
            Intents.ACTION_TOGGLE -> deps.controller.dispatch(Input.Toggle)
            Intents.ACTION_CANCEL -> deps.controller.dispatch(Input.Cancel)
            Intents.ACTION_RETRY -> deps.controller.retryLast()
            Intents.ACTION_HIDE -> setVisible(false)
            Intents.ACTION_SHOW -> setVisible(true)
            Intents.ACTION_QUIT -> {
                stopSelf()
                return START_NOT_STICKY
            }
            else -> Unit
        }
        refreshNotification()
        return START_STICKY
    }

    // --- foreground ----------------------------------------------------------------------------------

    override fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** `startForeground` with the type [ForegroundTypes.of] picks for this API level. False when the system refused. */
    private fun startForegroundTyped(mic: Boolean): Boolean {
        val type = ForegroundTypes.of(mic, Sdk.int)
        return try {
            ServiceCompat.startForeground(this, Notifications.ID_FOREGROUND, Notifications.build(this, notificationState(micOverride = mic)), type)
            true
        } catch (e: RuntimeException) {
            // ForegroundServiceStartNotAllowedException (API 31+, an IllegalStateException), SecurityException (missing
            // permission or a microphone start from the background) and IllegalArgumentException (a type the platform
            // rejects against the manifest): refuse the start instead of crashing the process into a sticky restart loop.
            OtLog.w(TAG, "startForeground refused (mic=$mic)", e)
            false
        }
    }

    /** Upgrades the foreground service to the microphone type. True when the system accepted it. */
    override fun promoteMic(): Boolean {
        if (!hasMicPermission()) return false
        if (promotedFlow.value) return true
        if (!startForegroundTyped(mic = true)) return false
        promotedFlow.value = true
        refreshNotification()
        return true
    }

    override fun demote() {
        if (!promotedFlow.value) return
        promotedFlow.value = false
        startForegroundTyped(mic = false)
        refreshNotification()
    }

    override fun startBootstrap(): Boolean = windows.canStartActivitiesFromBackground() && try {
        // Without an exemption (the overlay permission, or a connected accessibility service, which the system binds)
        // Android 10+ drops a background activity start silently (no exception), so report it as unavailable instead of
        // making the controller wait for an activity that never opens.
        startActivity(
            Intent(this, MicBootstrapActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS),
        )
        true
    } catch (e: RuntimeException) {
        OtLog.w(TAG, "bootstrap activity refused", e)
        false
    }

    override fun notifyNeedsApp() {
        // Process-wide, not per service instance: the service is recreated by the tile, the notification and the app,
        // and each new instance would otherwise post the high-importance alert again.
        if (!hintPosted.compareAndSet(false, true)) return
        Notifications.postEnableMicHint(this)
    }

    // --- observers -----------------------------------------------------------------------------------

    private fun startObservers() {
        if (observersStarted) return
        observersStarted = true
        val overlay = BubbleOverlay(applicationContext, windows, deps.controller, deps.icons, scope, this, deps.frames)
        this.overlay = overlay
        scope.launch {
            deps.config.config.collect { cfg ->
                overlay.configure(cfg, isSystemDark())
                syncWindow()
                refreshNotification()
            }
        }
        scope.launch {
            deps.controller.state
                .distinctUntilChanged { a, b -> a.copy(elapsedMs = 0) == b.copy(elapsedMs = 0) }
                .collect { ui ->
                    overlay.onState(ui)
                    refreshNotification()
                    refreshTile(ui)
                    watchIdle(ui)
                }
        }
        scope.launch {
            deps.overlayHost.connected.collect {
                overlay.onHostChanged()
                syncWindow()
                refreshNotification()
            }
        }
        scope.launch {
            deps.controller.retryInfo.collect { refreshNotification() }
        }
    }

    private fun isSystemDark(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** The window shows exactly while the bubble is enabled and visible and a host exists. */
    private fun syncWindow() {
        val overlay = overlay ?: return
        val p = deps.config.snapshot().bubble
        if (p.enabled && p.visible) {
            if (!overlay.isShown) overlay.show()
        } else if (overlay.isShown) {
            overlay.hide()
        }
    }

    private fun watchIdle(ui: DictationUiState) {
        idleStop?.cancel()
        idleStop = null
        // started only for the tile or a notification action while the bubble is off: do not linger once the dictation is over
        if (ui.phase == UiPhase.IDLE && !deps.config.snapshot().bubble.enabled) {
            idleStop = scope.launch {
                delay(IDLE_STOP_MS)
                if (!deps.config.snapshot().bubble.enabled && deps.controller.state.value.phase == UiPhase.IDLE) stopSelf()
            }
        }
    }

    private fun setVisible(visible: Boolean) {
        scope.launch {
            deps.config.update { it.copy(bubble = it.bubble.copy(visible = visible)) }
            syncWindow()
            refreshNotification()
        }
    }

    // --- notification and tile -----------------------------------------------------------------------

    private fun notificationState(micOverride: Boolean? = null): Notifications.State {
        val ui = deps.controller.state.value
        val p = deps.config.snapshot().bubble
        return Notifications.State(
            phase = ui.phase,
            canRetry = ui.canRetry,
            micPromoted = micOverride ?: promotedFlow.value,
            bubbleVisible = p.visible,
            noHost = windows.kind() == OverlayWindows.Kind.NONE,
        )
    }

    private fun refreshNotification() {
        val s = notificationState()
        if (s == lastNotified) return
        lastNotified = s
        Notifications.update(this, s)
    }

    private fun refreshTile(ui: DictationUiState) {
        val busy = ui.phase
        if (busy == lastTilePhase) return
        lastTilePhase = busy
        DictationTileService.requestRefresh(this)
    }

    // --- OverlayActions ------------------------------------------------------------------------------

    override fun openRoute(route: String) {
        try {
            Intents.openRoute(this, route)
        } catch (e: RuntimeException) {
            OtLog.w(TAG, "open route refused, posting a notification", e)
            Notifications.postRouteFallback(this, getString(com.opentalk.android.R.string.app_name), route)
        }
    }

    override fun hideBubble() {
        setVisible(false)
    }

    override fun commitPosition(edge: SnapMath.Edge, yFraction: Float) {
        scope.launch {
            deps.config.update { it.copy(bubble = it.bubble.copy(edge = edge.wire, yFraction = yFraction)) }
        }
    }

    override fun onToast(toast: Toast) {
        com.opentalk.android.bubble.ToastActions(
            context = this,
            controller = deps.controller,
            backgroundStartAllowed = { windows.canStartActivitiesFromBackground() },
            fallback = { title, route -> Notifications.postRouteFallback(this, title, route) },
        ).perform(toast)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.onConfigurationChanged(newConfig)
    }

    override fun onDestroy() {
        if (MicForegroundHolder.impl === micController) MicForegroundHolder.impl = null
        overlay?.destroy()
        overlay = null
        if (current === this) current = null
        idleStop?.cancel()
        scope.cancel()
        // The controller is app-scoped (AppGraph) and outlives this service: shutdown() is final, so only the in-flight
        // dictation is cancelled and a later service start gets a working controller.
        deps.controller.dispatch(Input.Cancel)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        /** Set to false when spike S1e shows a non-focusable activity steals focus or the IME (PLAN 12.3 R2). */
        const val USE_BOOTSTRAP_ACTIVITY = true

        private const val TAG = "BubbleService"
        private const val IDLE_STOP_MS = 5000L

        /** The "open the app" microphone hint was posted by this process (R3). */
        private val hintPosted = java.util.concurrent.atomic.AtomicBoolean(false)

        @androidx.annotation.VisibleForTesting
        fun resetHintForTests() = hintPosted.set(false)

        /** The running service, for [MicBootstrapActivity] (same process; cleared in `onDestroy`). */
        @Volatile
        var current: BubbleService? = null
            private set
    }
}
