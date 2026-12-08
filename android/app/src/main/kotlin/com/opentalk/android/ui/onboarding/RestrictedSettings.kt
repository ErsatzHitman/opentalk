package com.opentalk.android.ui.onboarding

import android.app.AppOpsManager
import android.content.Context
import android.os.Build

/**
 * Android's "restricted settings" (Android 13+): for an app installed from an APK file, the system greys out the
 * switches of some special permissions until the user allows them in App info → ⋮ → "Allow restricted settings".
 * Accessibility is restricted from Android 13; "Display over other apps" from Android 15. Apps installed from an app
 * store, or with `adb install`, are not affected.
 *
 * Detection follows other open-source dictation apps (ownvoice, Notchy): the `android:access_restricted_settings` app op
 * when Android exposes it (13 and 14), else the install source (Android 15 keeps the op from the app).
 */
enum class Restriction {
    /** Not restricted: the switch works. */
    NONE,

    /** Android reports the switch as blocked for this app. */
    BLOCKED,

    /** Installed from a file on a version that restricts the switch; Android does not say, so assume it is blocked. */
    LIKELY,
}

/** Which special permission the user is trying to turn on. */
enum class RestrictedSwitch(val fromSdk: Int) {
    ACCESSIBILITY(Build.VERSION_CODES.TIRAMISU),
    OVERLAY(35), // Build.VERSION_CODES.VANILLA_ICE_CREAM
}

object RestrictedSettings {
    /** `PackageInstaller.PACKAGE_SOURCE_LOCAL_FILE` and `PACKAGE_SOURCE_DOWNLOADED_FILE` (API 33). */
    private val FILE_SOURCES = setOf(3, 4)

    /**
     * Pure rule. [opMode] is the `android:access_restricted_settings` app op mode (null when Android does not expose it),
     * [packageSource] is `InstallSourceInfo.packageSource` (null when unknown).
     */
    fun classify(switch: RestrictedSwitch, sdk: Int, opMode: Int?, packageSource: Int?): Restriction = when {
        sdk < switch.fromSdk -> Restriction.NONE
        opMode == AppOpsManager.MODE_ALLOWED -> Restriction.NONE
        // ERRORED: blocked and never tried; IGNORED: the user already hit Android's "restricted setting" message.
        opMode == AppOpsManager.MODE_ERRORED || opMode == AppOpsManager.MODE_IGNORED -> Restriction.BLOCKED
        packageSource in FILE_SOURCES -> Restriction.LIKELY
        else -> Restriction.NONE
    }

    fun read(context: Context, switch: RestrictedSwitch): Restriction {
        val sdk = Build.VERSION.SDK_INT
        if (sdk < switch.fromSdk) return Restriction.NONE
        return classify(switch, sdk, opMode(context), packageSource(context))
    }

    private fun opMode(context: Context): Int? = runCatching {
        context.getSystemService(AppOpsManager::class.java)
            ?.unsafeCheckOpNoThrow("android:access_restricted_settings", context.applicationInfo.uid, context.packageName)
    }.getOrNull()

    private fun packageSource(context: Context): Int? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        runCatching { context.packageManager.getInstallSourceInfo(context.packageName).packageSource }.getOrNull()
    } else {
        null
    }
}
