package com.opentalk.android.ui.onboarding

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.opentalk.android.access.OpenTalkAccessibilityService
import com.opentalk.android.api.OverlayHostProvider

/** What the wizard and Home know about the runtime permissions (PLAN 12.2). Immutable; re-read in `onResume`. */
data class PermissionState(
    val mic: Boolean = false,
    val notifications: Boolean = false,
    /** The accessibility service is enabled in system settings or currently connected. */
    val accessibility: Boolean = false,
    val overlay: Boolean = false,
    /** The app is exempt from battery optimisation. */
    val battery: Boolean = false,
) {
    /** The bubble can be enabled when the microphone is granted AND (accessibility OR overlay) (PLAN 12.2). */
    val canEnableBubble: Boolean get() = mic && (accessibility || overlay)
}

/** Wizard steps in the order of PLAN 12.2. */
enum class OnboardingStep { MIC, NOTIFICATIONS, ACCESSIBILITY, OVERLAY, SPEECH_TO_TEXT, BATTERY }

enum class StepStatus {
    DONE,

    /** Must be completed (possibly by its alternative) before the bubble can be enabled. */
    REQUIRED,

    /** May be skipped. */
    OPTIONAL,
}

data class StepState(val step: OnboardingStep, val status: StepStatus) {
    val canSkip: Boolean get() = status == StepStatus.OPTIONAL
    val done: Boolean get() = status == StepStatus.DONE
}

/** Pure wizard rules. */
object OnboardingLogic {
    /**
     * A request that came back denied is final only when the system will not show its dialog again: since Android 11 the
     * dialog is shown a second time after the first "Don't allow", and only then (or with "Don't ask again") does
     * `shouldShowRequestPermissionRationale` turn false. One accidental denial must not send the user to Settings.
     */
    fun permanentlyDenied(granted: Boolean, shouldShowRationale: Boolean): Boolean = !granted && !shouldShowRationale

    /**
     * The six steps with their status. The overlay permission is a "recommended backup" that is skippable once
     * accessibility is on (it hosts the bubble window), and required otherwise; accessibility is likewise
     * optional when the overlay permission already covers the bubble.
     */
    fun steps(perms: PermissionState, sttConfigured: Boolean): List<StepState> = listOf(
        StepState(OnboardingStep.MIC, if (perms.mic) StepStatus.DONE else StepStatus.REQUIRED),
        StepState(OnboardingStep.NOTIFICATIONS, if (perms.notifications) StepStatus.DONE else StepStatus.OPTIONAL),
        StepState(
            OnboardingStep.ACCESSIBILITY,
            when {
                perms.accessibility -> StepStatus.DONE
                perms.overlay -> StepStatus.OPTIONAL
                else -> StepStatus.REQUIRED
            },
        ),
        StepState(
            OnboardingStep.OVERLAY,
            when {
                perms.overlay -> StepStatus.DONE
                perms.accessibility -> StepStatus.OPTIONAL
                else -> StepStatus.REQUIRED
            },
        ),
        StepState(OnboardingStep.SPEECH_TO_TEXT, if (sttConfigured) StepStatus.DONE else StepStatus.OPTIONAL),
        StepState(OnboardingStep.BATTERY, if (perms.battery) StepStatus.DONE else StepStatus.OPTIONAL),
    )

    /** The wizard can be finished once the bubble can be enabled. */
    fun canFinish(perms: PermissionState): Boolean = perms.canEnableBubble
}

/** Parsing of `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` (pure, testable). */
object AccessibilityServices {
    /** True when [raw] (`pkg/cls:pkg/.cls:...`) lists [serviceClass] of [packageName]. */
    fun isEnabled(raw: String?, packageName: String, serviceClass: String): Boolean {
        if (raw.isNullOrBlank()) return false
        return raw.split(':').any { entry ->
            val slash = entry.indexOf('/')
            if (slash <= 0) return@any false
            val pkg = entry.substring(0, slash).trim()
            var cls = entry.substring(slash + 1).trim()
            if (cls.startsWith(".")) cls = pkg + cls
            pkg.equals(packageName, ignoreCase = true) && cls.equals(serviceClass, ignoreCase = true)
        }
    }
}

/** Reads the current [PermissionState]. */
fun interface PermissionChecker {
    fun read(): PermissionState
}

/** The production checker: framework reads only, no side effects. */
class AndroidPermissionChecker(private val context: Context, private val overlayHost: OverlayHostProvider) : PermissionChecker {
    override fun read(): PermissionState {
        val raw = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        val enabled = AccessibilityServices.isEnabled(raw, context.packageName, OpenTalkAccessibilityService::class.java.name)
        val power = context.getSystemService(PowerManager::class.java)
        return PermissionState(
            mic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
            notifications = NotificationManagerCompat.from(context).areNotificationsEnabled(),
            accessibility = enabled || overlayHost.connected.value,
            overlay = Settings.canDrawOverlays(context),
            battery = power?.isIgnoringBatteryOptimizations(context.packageName) ?: false,
        )
    }
}

/** The system screens the wizard opens. */
object PermissionIntents {
    fun accessibilitySettings(): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

    fun overlaySettings(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.packageName))

    /** Needs no permission, unlike `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (PLAN 12.1). */
    fun batterySettings(): Intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    /** App info: its three-dot menu holds "Allow restricted settings" for sideloaded builds (Android 13+). */
    fun appInfo(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName))

    fun appNotificationSettings(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
}
