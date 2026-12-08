package com.opentalk.android.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import android.graphics.Color
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.opentalk.android.OpenTalkApp
import com.opentalk.android.ui.nav.OpenTalkNavHost
import com.opentalk.android.util.Intents
import com.opentalk.android.util.Routes

/**
 * Launcher activity: edge-to-edge Compose host. It opens the screen named by `Intents.EXTRA_ROUTE` (toast and
 * notification deep links), opens the wizard on the very first run, and promotes the bubble service to the
 * microphone type whenever the bubble is on and the microphone is granted (PLAN 12.3 path 2a).
 */
class MainActivity : ComponentActivity() {
    private val deps: UiDeps by lazy { (application as OpenTalkApp).graph.toUiDeps() }
    private var pendingRoute by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            pendingRoute = routeOf(intent) ?: if (!deps.config.snapshot().bubble.onboardingDone) Routes.ONBOARDING else null
        }
        setContent {
            val cfg by deps.config.config.collectAsStateWithLifecycle()
            // The bar icons follow the app's own theme choice, not the system night mode `enableEdgeToEdge()` defaults to:
            // Dark on a light system would otherwise draw dark icons on the near-black background, and the reverse.
            val dark = isDarkTheme(cfg.theme, isSystemInDarkTheme())
            DisposableEffect(dark) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark },
                    navigationBarStyle = SystemBarStyle.auto(NAV_LIGHT_SCRIM, NAV_DARK_SCRIM) { dark },
                )
                onDispose {}
            }
            CompositionLocalProvider(LocalUiDeps provides deps) {
                OpenTalkTheme(cfg.theme) {
                    OpenTalkNavHost(pendingRoute = pendingRoute, onRouteHandled = { pendingRoute = null })
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        routeOf(intent)?.let { pendingRoute = it }
    }

    override fun onStart() {
        super.onStart()
        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (shouldPromoteMic(deps.config.snapshot().bubble.enabled, micGranted)) Intents.promoteMic(this)
    }

    private fun routeOf(intent: Intent?): String? = intent?.getStringExtra(Intents.EXTRA_ROUTE)?.takeIf { Routes.isKnown(it) }

    companion object {
        // the scrims `enableEdgeToEdge()` uses by default for the navigation bar
        private val NAV_LIGHT_SCRIM = 0xE6FFFFFF.toInt()
        private val NAV_DARK_SCRIM = 0x801B1B1B.toInt()

        /** `onStart` promotes the service only when the bubble is on and the microphone is granted. */
        internal fun shouldPromoteMic(bubbleEnabled: Boolean, micGranted: Boolean): Boolean = bubbleEnabled && micGranted
    }
}
