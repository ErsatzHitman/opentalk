package com.opentalk.android.ui.onboarding

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.opentalk.android.access.OpenTalkAccessibilityService
import com.opentalk.android.api.OverlayHostProvider
import com.opentalk.android.ime.VoiceKeyboardService

/** What the setup and Home know about the runtime permissions. Immutable; re-read in `onResume`. */
data class PermissionState(
    val mic: Boolean = false,
    val notifications: Boolean = false,
    /** The accessibility service is enabled in system settings or currently connected. */
    val accessibility: Boolean = false,
    val overlay: Boolean = false,
    /** The app is exempt from battery optimisation. */
    val battery: Boolean = false,
    /** The OpenTalk voice keyboard is enabled in the system's keyboard list. */
    val keyboard: Boolean = false,
    /** Android greys out the accessibility switch for this install until restricted settings are allowed. */
    val accessibilityRestriction: Restriction = Restriction.NONE,
    /** Same for "Display over other apps" (Android 15+). */
    val overlayRestriction: Restriction = Restriction.NONE,
    /** Android's own bubble exists on this phone (Android 11+). */
    val systemBubbleSupported: Boolean = false,
    /** The user turned the Android bubble on in OpenTalk. */
    val systemBubbleOn: Boolean = false,
    /** Android will show the Android bubble (notifications and the app's Bubbles setting allow it). */
    val systemBubbleAllowed: Boolean = false,
) {
    /** The Android bubble is on and Android shows it: a floating bubble with no restricted setting. */
    val systemBubble: Boolean get() = systemBubbleOn && systemBubbleAllowed

    /** The bubble can be enabled when the microphone is granted AND (accessibility OR overlay): one of them hosts its window. */
    val canEnableBubble: Boolean get() = mic && (accessibility || overlay)

    /** Some way to dictate exists: either bubble, or the voice keyboard. */
    val canDictate: Boolean get() = mic && (canEnableBubble || systemBubble || keyboard)

    /** Dictated text goes straight into the field (keyboard or accessibility), instead of only being copied. */
    val canType: Boolean get() = accessibility || keyboard
}

/** The setup pages, one at a time. */
enum class OnboardingStep { WELCOME, MIC, NOTIFICATIONS, BUBBLE, TYPING, SPEECH_TO_TEXT, DONE }

enum class StepStatus {
    DONE,

    /** Must be completed before dictation can work. */
    REQUIRED,

    /** May be skipped. */
    OPTIONAL,

    /** A page without a permission (welcome, summary). */
    INFO,
}

data class StepState(val step: OnboardingStep, val status: StepStatus) {
    val canSkip: Boolean get() = status == StepStatus.OPTIONAL
    val done: Boolean get() = status == StepStatus.DONE
}

/** Pure setup rules. */
object OnboardingLogic {
    /**
     * A request that came back denied is final only when the system will not show its dialog again: since Android 11 the
     * dialog is shown a second time after the first "Don't allow", and only then (or with "Don't ask again") does
     * `shouldShowRequestPermissionRationale` turn false. One accidental denial must not send the user to Settings.
     */
    fun permanentlyDenied(granted: Boolean, shouldShowRationale: Boolean): Boolean = !granted && !shouldShowRationale

    /**
     * The pages with their status. Notifications are a page only where Android asks for them at runtime (13+) or
     * where they were turned off. The bubble is optional when the voice keyboard is on, and the keyboard and
     * accessibility ("typing") are optional: without them dictations are copied for the user to paste.
     */
    fun steps(perms: PermissionState, sttConfigured: Boolean, sdk: Int = Build.VERSION.SDK_INT): List<StepState> = buildList {
        add(StepState(OnboardingStep.WELCOME, StepStatus.INFO))
        add(StepState(OnboardingStep.MIC, if (perms.mic) StepStatus.DONE else StepStatus.REQUIRED))
        if (sdk >= Build.VERSION_CODES.TIRAMISU || !perms.notifications) {
            add(StepState(OnboardingStep.NOTIFICATIONS, if (perms.notifications) StepStatus.DONE else StepStatus.OPTIONAL))
        }
        // Either bubble completes this page; accessibility alone can host the classic bubble's window.
        val bubbleDone = perms.accessibility || perms.overlay || perms.systemBubble
        add(StepState(OnboardingStep.BUBBLE, if (bubbleDone) StepStatus.DONE else StepStatus.OPTIONAL))
        add(StepState(OnboardingStep.TYPING, if (perms.canType) StepStatus.DONE else StepStatus.OPTIONAL))
        add(StepState(OnboardingStep.SPEECH_TO_TEXT, if (sttConfigured) StepStatus.DONE else StepStatus.OPTIONAL))
        add(StepState(OnboardingStep.DONE, StepStatus.INFO))
    }

    /** The setup can be finished once the microphone is granted and there is a way to dictate (bubble or keyboard). */
    fun canFinish(perms: PermissionState): Boolean = perms.canDictate

    /**
     * The page to open first: the welcome on a fresh install, until the microphone is allowed; after that (setup
     * reopened, or the app restarted mid-setup from a system settings screen) the first page that still needs something.
     */
    fun firstPage(steps: List<StepState>, firstRun: Boolean): Int {
        val micDone = steps.any { it.step == OnboardingStep.MIC && it.status == StepStatus.DONE }
        if (firstRun && !micDone) return 0
        val i = steps.indexOfFirst { it.status == StepStatus.REQUIRED || it.status == StepStatus.OPTIONAL }
        return if (i >= 0) i else steps.lastIndex
    }
}

/** Parsing of `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` and enabled input-method ids (pure, testable). */
object AccessibilityServices {
    /** True when [raw] (`pkg/cls:pkg/.cls:...`) lists [serviceClass] of [packageName]. */
    fun isEnabled(raw: String?, packageName: String, serviceClass: String): Boolean {
        if (raw.isNullOrBlank()) return false
        return raw.split(':').any { entry ->
            // input-method lists may append subtype ids after ';' (`pkg/.Ime;123;456`)
            val component = entry.substringBefore(';')
            val slash = component.indexOf('/')
            if (slash <= 0) return@any false
            val pkg = component.substring(0, slash).trim()
            var cls = component.substring(slash + 1).trim()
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
class AndroidPermissionChecker(
    private val context: Context,
    private val overlayHost: OverlayHostProvider,
    private val systemBubble: com.opentalk.android.ui.SystemBubbleControl = com.opentalk.android.ui.NoSystemBubble,
) : PermissionChecker {
    override fun read(): PermissionState {
        val resolver = context.contentResolver
        val a11yRaw = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        val accessibility = AccessibilityServices.isEnabled(a11yRaw, context.packageName, OpenTalkAccessibilityService::class.java.name) ||
            overlayHost.connected.value
        // Settings.Secure.ENABLED_INPUT_METHODS throws for apps targeting Android 14+: ask InputMethodManager instead.
        val imeRaw = try {
            context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                ?.enabledInputMethodList?.joinToString(":") { it.id }
        } catch (e: RuntimeException) {
            null
        }
        val overlay = Settings.canDrawOverlays(context)
        val power = context.getSystemService(PowerManager::class.java)
        return PermissionState(
            mic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
            notifications = NotificationManagerCompat.from(context).areNotificationsEnabled(),
            accessibility = accessibility,
            overlay = overlay,
            battery = power?.isIgnoringBatteryOptimizations(context.packageName) ?: false,
            keyboard = AccessibilityServices.isEnabled(imeRaw, context.packageName, VoiceKeyboardService::class.java.name),
            accessibilityRestriction = if (accessibility) Restriction.NONE else RestrictedSettings.read(context, RestrictedSwitch.ACCESSIBILITY),
            overlayRestriction = if (overlay) Restriction.NONE else RestrictedSettings.read(context, RestrictedSwitch.OVERLAY),
            systemBubbleSupported = systemBubble.supported,
            systemBubbleOn = systemBubble.isOn(),
            systemBubbleAllowed = systemBubble.allowed(),
        )
    }
}

/** The system screens the setup opens. */
object PermissionIntents {
    fun accessibilitySettings(): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

    /** The accessibility page of OpenTalk itself where Android supports deep links to it (13+), else the list. */
    fun accessibilityDetail(context: Context): Intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS").putExtra(
            Intent.EXTRA_COMPONENT_NAME,
            android.content.ComponentName(context, OpenTalkAccessibilityService::class.java).flattenToString(),
        )
    } else {
        accessibilitySettings()
    }

    fun overlaySettings(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.packageName))

    fun keyboardSettings(): Intent = Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)

    /** Needs no permission, unlike `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`. */
    fun batterySettings(): Intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    /** App info: its three-dot menu holds "Allow restricted settings" for apps installed from a file (Android 13+). */
    fun appInfo(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName))

    fun appNotificationSettings(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
}
