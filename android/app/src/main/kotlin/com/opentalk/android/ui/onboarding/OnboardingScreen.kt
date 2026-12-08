package com.opentalk.android.ui.onboarding

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.opentalk.android.R
import com.opentalk.android.ui.OpenTalkTheme
import com.opentalk.android.ui.components.ScreenScaffold
import com.opentalk.android.ui.stt.SttActions
import com.opentalk.android.ui.stt.SttContent
import com.opentalk.android.ui.stt.SttUiState
import com.opentalk.android.ui.stt.SttViewModel
import com.opentalk.android.ui.uiViewModel

class OnboardingActions(
    val onRequestMic: () -> Unit = {},
    val onRequestNotifications: () -> Unit = {},
    val onOpenAccessibility: () -> Unit = {},
    val onOpenAppInfo: () -> Unit = {},
    val onOpenOverlay: () -> Unit = {},
    val onOpenBattery: () -> Unit = {},
    val onSkip: (OnboardingStep) -> Unit = {},
    val onFinish: () -> Unit = {},
)

/** Opens a system screen; an OEM that lacks it must not crash the wizard. */
private fun Context.openSettings(intent: Intent) {
    try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: ActivityNotFoundException) {
        // No handler on this device; the card keeps showing its instructions.
    }
}

private tailrec fun Context.activity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.activity()
    else -> null
}

private fun Context.shouldShowRationale(permission: String): Boolean =
    activity()?.let { androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(it, permission) } ?: false

/** The permissions wizard (route `onboarding`), in the order of PLAN 12.2. */
@Composable
fun OnboardingScreen(onBack: () -> Unit, onDone: () -> Unit) {
    val vm = uiViewModel { OnboardingViewModel(it) }
    val sttVm = uiViewModel(key = "onboarding-stt") { SttViewModel(it) }
    val state by vm.state.collectAsStateWithLifecycle()
    val sttState by sttVm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        vm.refresh()
        sttVm.refresh()
    }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        vm.onMicResult(granted, context.shouldShowRationale(Manifest.permission.RECORD_AUDIO))
    }
    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        vm.onNotificationResult()
        // A refusal the system will not ask about again: the launcher now answers at once, so the app's own notification
        // settings are the only way left to allow them.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            OnboardingLogic.permanentlyDenied(granted, context.shouldShowRationale(Manifest.permission.POST_NOTIFICATIONS))
        ) {
            context.openSettings(PermissionIntents.appNotificationSettings(context))
        }
    }

    val host = com.opentalk.android.ui.components.rememberMessageHost(sttVm.messages)
    ScreenScaffold(title = stringResource(R.string.ui_onboarding_title), onBack = onBack, snackbarHostState = host) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
            OnboardingContent(
                state = state,
                actions = OnboardingActions(
                    onRequestMic = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                    onRequestNotifications = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            // a refusal the system will not ask about again comes back at once and opens the settings (above)
                            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            context.openSettings(PermissionIntents.appNotificationSettings(context))
                        }
                    },
                    onOpenAccessibility = { context.openSettings(PermissionIntents.accessibilitySettings()) },
                    onOpenAppInfo = { context.openSettings(PermissionIntents.appInfo(context)) },
                    onOpenOverlay = { context.openSettings(PermissionIntents.overlaySettings(context)) },
                    onOpenBattery = { context.openSettings(PermissionIntents.batterySettings()) },
                    onSkip = vm::skip,
                    onFinish = {
                        vm.finish()
                        onDone()
                    },
                ),
                sttContent = {
                    SttContent(
                        state = sttState,
                        actions = SttActions(
                            onEngine = sttVm::setEngine,
                            onProvider = sttVm::setProvider,
                            onModel = sttVm::setModel,
                            onSaveKey = sttVm::saveKey,
                            onRemoveKey = sttVm::removeKey,
                            onCustomBaseUrl = sttVm::setCustomBaseUrl,
                            onCustomModel = sttVm::setCustomModel,
                            onCortiEnvironment = sttVm::setCortiEnvironment,
                            onCortiTenant = sttVm::setCortiTenant,
                            onLanguage = sttVm::setLanguage,
                            onTest = sttVm::runTest,
                        ),
                        compact = true,
                    )
                },
            )
        }
    }
}

@StringRes
private fun title(step: OnboardingStep): Int = when (step) {
    OnboardingStep.MIC -> R.string.ui_onb_mic_title
    OnboardingStep.NOTIFICATIONS -> R.string.ui_onb_notif_title
    OnboardingStep.ACCESSIBILITY -> R.string.ui_onb_access_title
    OnboardingStep.OVERLAY -> R.string.ui_onb_overlay_title
    OnboardingStep.SPEECH_TO_TEXT -> R.string.ui_onb_stt_title
    OnboardingStep.BATTERY -> R.string.ui_onb_battery_title
}

@StringRes
private fun description(step: OnboardingStep): Int = when (step) {
    OnboardingStep.MIC -> R.string.ui_onb_mic_desc
    OnboardingStep.NOTIFICATIONS -> R.string.ui_onb_notif_desc
    OnboardingStep.ACCESSIBILITY -> R.string.a11y_service_description
    OnboardingStep.OVERLAY -> R.string.ui_onb_overlay_desc
    OnboardingStep.SPEECH_TO_TEXT -> R.string.ui_onb_stt_desc
    OnboardingStep.BATTERY -> R.string.ui_onb_battery_desc
}

@Composable
fun OnboardingContent(
    state: OnboardingUiState,
    actions: OnboardingActions,
    sttContent: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            stringResource(R.string.ui_onboarding_intro),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        state.steps.forEachIndexed { index, step ->
            StepCard(
                number = index + 1,
                step = step,
                skipped = step.step in state.skipped,
                actions = actions,
                micBlocked = state.micBlocked,
                sttContent = sttContent,
            )
        }
        Button(
            onClick = actions.onFinish,
            enabled = state.canFinish,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        ) { Text(stringResource(R.string.ui_onboarding_finish)) }
        if (!state.canFinish) {
            Text(
                stringResource(R.string.ui_onboarding_finish_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
    }
}

@Composable
private fun StepCard(
    number: Int,
    step: StepState,
    skipped: Boolean,
    actions: OnboardingActions,
    micBlocked: Boolean,
    sttContent: @Composable () -> Unit,
) {
    var helpOpen by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.ui_onb_step_number, number), style = MaterialTheme.typography.labelLarge)
                Text(stringResource(title(step.step)), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text(
                    stringResource(
                        when {
                            step.done -> R.string.ui_onb_status_done
                            skipped -> R.string.ui_onb_status_skipped
                            step.canSkip -> R.string.ui_onb_status_optional
                            else -> R.string.ui_onb_status_required
                        },
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (step.done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(stringResource(description(step.step)), style = MaterialTheme.typography.bodyMedium)
            if (!step.done) {
                when (step.step) {
                    OnboardingStep.MIC -> {
                        if (micBlocked) {
                            Text(stringResource(R.string.ui_onb_mic_blocked), style = MaterialTheme.typography.bodySmall)
                            Button(onClick = actions.onOpenAppInfo) { Text(stringResource(R.string.ui_onb_open_app_info)) }
                        } else {
                            Button(onClick = actions.onRequestMic) { Text(stringResource(R.string.ui_onb_allow)) }
                        }
                    }
                    OnboardingStep.NOTIFICATIONS -> Button(onClick = actions.onRequestNotifications) { Text(stringResource(R.string.ui_onb_allow)) }
                    OnboardingStep.ACCESSIBILITY -> {
                        Button(onClick = actions.onOpenAccessibility) { Text(stringResource(R.string.ui_onb_open_access)) }
                        TextButton(onClick = { helpOpen = !helpOpen }) { Text(stringResource(R.string.ui_onb_restricted_toggle)) }
                        if (helpOpen) {
                            Text(stringResource(R.string.ui_onb_restricted_help), style = MaterialTheme.typography.bodySmall)
                            OutlinedButton(onClick = actions.onOpenAppInfo) { Text(stringResource(R.string.ui_onb_open_app_info)) }
                        }
                    }
                    OnboardingStep.OVERLAY -> Button(onClick = actions.onOpenOverlay) { Text(stringResource(R.string.ui_onb_open_overlay)) }
                    OnboardingStep.SPEECH_TO_TEXT -> sttContent()
                    OnboardingStep.BATTERY -> {
                        Button(onClick = actions.onOpenBattery) { Text(stringResource(R.string.ui_onb_open_battery)) }
                        Text(stringResource(R.string.ui_onb_battery_oem), style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (step.canSkip && !skipped) {
                    TextButton(onClick = { actions.onSkip(step.step) }) { Text(stringResource(R.string.ui_onb_skip)) }
                }
            }
        }
    }
}

private fun previewSteps(perms: PermissionState) = OnboardingLogic.steps(perms, sttConfigured = false)

@Preview(showBackground = true)
@Composable
private fun OnboardingScreenPreview() {
    val perms = PermissionState(mic = true, accessibility = false, overlay = false)
    OpenTalkTheme {
        ScreenScaffold(title = stringResource(R.string.ui_onboarding_title), onBack = {}) { padding ->
            Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
                OnboardingContent(
                    state = OnboardingUiState(perms = perms, steps = previewSteps(perms), canFinish = false),
                    actions = OnboardingActions(),
                    sttContent = { SttContent(SttUiState(), SttActions(), compact = true) },
                )
            }
        }
    }
}
