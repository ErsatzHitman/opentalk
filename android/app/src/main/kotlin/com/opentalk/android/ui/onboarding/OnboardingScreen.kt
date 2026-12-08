package com.opentalk.android.ui.onboarding

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Accessibility
import androidx.compose.material.icons.filled.BubbleChart
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.TaskAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.opentalk.android.R
import com.opentalk.android.ui.OpenTalkTheme
import com.opentalk.android.ui.components.SettingsGroup
import com.opentalk.android.ui.components.rememberMessageHost
import com.opentalk.android.ui.stt.SttActions
import com.opentalk.android.ui.stt.SttContent
import com.opentalk.android.ui.stt.SttUiState
import com.opentalk.android.ui.stt.SttViewModel
import com.opentalk.android.ui.uiViewModel

class OnboardingActions(
    val onNext: () -> Unit = {},
    val onBack: () -> Unit = {},
    val onRequestMic: () -> Unit = {},
    val onRequestNotifications: () -> Unit = {},
    val onOpenOverlay: () -> Unit = {},
    val onSystemBubble: () -> Unit = {},
    val onBubbleSettings: () -> Unit = {},
    val onOpenAccessibility: () -> Unit = {},
    val onOpenKeyboards: () -> Unit = {},
    val onPickKeyboard: () -> Unit = {},
    val onOpenAppInfo: () -> Unit = {},
    val onFinish: () -> Unit = {},
)

/** Opens a system screen; an OEM that lacks it must not crash the setup. */
private fun Context.openSettings(intent: Intent, fallback: Intent? = null) {
    try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: ActivityNotFoundException) {
        if (fallback != null) openSettings(fallback)
    }
}

private tailrec fun Context.activity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.activity()
    else -> null
}

private fun Context.shouldShowRationale(permission: String): Boolean =
    activity()?.let { androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(it, permission) } ?: false

/** First-run setup (route `onboarding`): one page per thing Android needs, with a progress bar. */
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
    val goBack = { if (!vm.back()) onBack() }
    BackHandler(onBack = goBack)

    val host = rememberMessageHost(sttVm.messages)
    OnboardingFrame(
        state = state,
        snackbar = { SnackbarHost(host) },
        actions = OnboardingActions(
            onNext = vm::next,
            onBack = goBack,
            onRequestMic = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) },
            onRequestNotifications = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    context.openSettings(PermissionIntents.appNotificationSettings(context))
                }
            },
            onOpenOverlay = { context.openSettings(PermissionIntents.overlaySettings(context)) },
            onSystemBubble = { if (!vm.turnOnSystemBubble()) context.openSettings(vm.bubbleSettingsIntent()) },
            onBubbleSettings = { context.openSettings(vm.bubbleSettingsIntent()) },
            onOpenAccessibility = {
                context.openSettings(PermissionIntents.accessibilityDetail(context), PermissionIntents.accessibilitySettings())
            },
            onOpenKeyboards = { context.openSettings(PermissionIntents.keyboardSettings()) },
            onPickKeyboard = { context.getSystemService(InputMethodManager::class.java)?.showInputMethodPicker() },
            onOpenAppInfo = { context.openSettings(PermissionIntents.appInfo(context)) },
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnboardingFrame(
    state: OnboardingUiState,
    actions: OnboardingActions,
    sttContent: @Composable () -> Unit,
    snackbar: @Composable () -> Unit = {},
) {
    val step = state.current ?: return
    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = {},
                    navigationIcon = {
                        if (state.showBack) {
                            IconButton(onClick = actions.onBack) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.ui_back))
                            }
                        }
                    },
                    actions = {
                        Text(
                            stringResource(R.string.onb_progress, state.page + 1, state.steps.size),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(end = 20.dp),
                        )
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
                )
                LinearProgressIndicator(
                    progress = { (state.page + 1f) / state.steps.size.coerceAtLeast(1) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                    drawStopIndicator = {},
                )
            }
        },
        bottomBar = { BottomButtons(state, step, actions) },
        snackbarHost = snackbar,
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { padding ->
        AnimatedContent(
            targetState = state.page,
            transitionSpec = {
                val dir = if (targetState > initialState) 1 else -1
                (slideInHorizontally { it / 4 * dir } + fadeIn()) togetherWith (slideOutHorizontally { -it / 4 * dir } + fadeOut())
            },
            label = "onboarding-page",
            modifier = Modifier.padding(padding).fillMaxSize(),
        ) { index ->
            val shown = state.steps.getOrNull(index) ?: step
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                PageBody(shown.step, state, actions, sttContent)
            }
        }
    }
}

/** The fixed bottom bar: the main action of the page, and "Not now" / "Continue" for what can wait. */
@Composable
private fun BottomButtons(state: OnboardingUiState, step: StepState, actions: OnboardingActions) {
    Surface(color = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val wide = Modifier.fillMaxWidth().height(52.dp)
            when (step.step) {
                OnboardingStep.WELCOME -> Button(actions.onNext, wide) { Text(stringResource(R.string.onb_get_started)) }
                OnboardingStep.MIC -> if (step.done) {
                    Button(actions.onNext, wide) { Text(stringResource(R.string.onb_continue)) }
                } else if (state.micBlocked) {
                    Button(actions.onOpenAppInfo, wide) { Text(stringResource(R.string.onb_open_app_info)) }
                } else {
                    Button(actions.onRequestMic, wide) { Text(stringResource(R.string.onb_mic_allow)) }
                }
                OnboardingStep.NOTIFICATIONS -> if (step.done) {
                    Button(actions.onNext, wide) { Text(stringResource(R.string.onb_continue)) }
                } else {
                    Button(actions.onRequestNotifications, wide) { Text(stringResource(R.string.onb_allow)) }
                    TextButton(actions.onNext, wide) { Text(stringResource(R.string.onb_not_now)) }
                }
                // Skipping is a quiet text button, so the page's own "Turn on" stays the one primary action.
                OnboardingStep.BUBBLE, OnboardingStep.TYPING, OnboardingStep.SPEECH_TO_TEXT -> if (step.done) {
                    Button(actions.onNext, wide) { Text(stringResource(R.string.onb_continue)) }
                } else {
                    TextButton(actions.onNext, wide) { Text(stringResource(R.string.onb_skip_for_now)) }
                }
                OnboardingStep.DONE -> {
                    Button(actions.onFinish, wide, enabled = state.canFinish) { Text(stringResource(R.string.onb_finish)) }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.PageBody(step: OnboardingStep, state: OnboardingUiState, actions: OnboardingActions, sttContent: @Composable () -> Unit) {
    val p = state.perms
    when (step) {
        OnboardingStep.WELCOME -> {
            Spacer(Modifier.height(24.dp))
            Hero(Icons.Filled.GraphicEq, R.string.onb_welcome_title, R.string.onb_welcome_body)
            SettingsGroup(Modifier.padding(top = 8.dp), inset = 0.dp) {
                InfoRow(Icons.Filled.Mic, R.string.onb_welcome_point_mic)
                InfoRow(Icons.Filled.BubbleChart, R.string.onb_welcome_point_bubble)
                InfoRow(Icons.Filled.Keyboard, R.string.onb_welcome_point_keyboard)
            }
        }
        OnboardingStep.MIC -> {
            Hero(Icons.Filled.Mic, R.string.onb_mic_title, R.string.onb_mic_body)
            if (p.mic) DoneChip(R.string.onb_mic_done)
            if (state.micBlocked) Hint(R.string.onb_mic_blocked)
        }
        OnboardingStep.NOTIFICATIONS -> {
            Hero(Icons.Filled.Notifications, R.string.onb_notif_title, R.string.onb_notif_body)
            if (p.notifications) DoneChip(R.string.onb_notif_done)
        }
        OnboardingStep.BUBBLE -> BubblePage(p, actions)
        OnboardingStep.TYPING -> TypingPage(p, actions)
        OnboardingStep.SPEECH_TO_TEXT -> {
            Hero(Icons.Filled.RecordVoiceOver, R.string.onb_stt_title, R.string.onb_stt_body)
            // The speech-to-text form brings its own 16 dp list inset: pull it out so it lines up with the title.
            Box(Modifier.bleedHorizontally(16.dp)) { sttContent() }
        }
        OnboardingStep.DONE -> {
            Spacer(Modifier.height(8.dp))
            Hero(Icons.Filled.TaskAlt, R.string.onb_done_title, if (state.canFinish) R.string.onb_done_body else R.string.onb_done_body_missing)
            SettingsGroup(inset = 0.dp) {
                SummaryRow(R.string.onb_sum_mic, p.mic)
                SummaryRow(R.string.onb_sum_bubble, p.canEnableBubble || p.systemBubble)
                SummaryRow(if (p.keyboard) R.string.onb_sum_keyboard else R.string.onb_sum_auto_typing, p.canType)
                SummaryRow(R.string.onb_sum_stt, state.sttConfigured)
            }
            if (!p.canType) Hint(R.string.onb_done_copy_note)
        }
    }
}

@Composable
private fun BubblePage(p: PermissionState, actions: OnboardingActions) {
    val classic = p.overlay || p.accessibility
    Hero(Icons.Filled.BubbleChart, R.string.onb_bubble_title, R.string.onb_bubble_body)
    if (p.systemBubbleSupported) {
        OptionCard(
            icon = Icons.Filled.ChatBubble,
            title = R.string.onb_sb_title,
            body = R.string.onb_sb_body,
            badge = R.string.onb_no_special_access,
            on = p.systemBubble,
        ) {
            when {
                p.systemBubble -> Unit
                p.systemBubbleOn -> {
                    Text(stringResource(R.string.onb_sb_blocked), style = MaterialTheme.typography.bodyMedium)
                    Button(actions.onBubbleSettings) { Text(stringResource(R.string.onb_sb_open_settings)) }
                }
                else -> Button(actions.onSystemBubble) { Text(stringResource(R.string.onb_turn_on)) }
            }
        }
    }
    OptionCard(
        icon = Icons.Filled.BubbleChart,
        title = R.string.onb_classic_title,
        body = R.string.onb_classic_body,
        badge = null,
        on = classic,
    ) {
        if (!classic) OutlinedButton(actions.onOpenOverlay) { Text(stringResource(R.string.onb_bubble_allow)) }
    }
    if (!classic && p.overlayRestriction != Restriction.NONE) {
        RestrictedCard(
            switchLabel = R.string.onb_restricted_overlay_switch,
            onTrySwitch = actions.onOpenOverlay,
            onOpenAppInfo = actions.onOpenAppInfo,
        )
    }
}

@Composable
private fun TypingPage(p: PermissionState, actions: OnboardingActions) {
    var disclosure by remember { mutableStateOf(false) }
    Hero(Icons.Filled.Keyboard, R.string.onb_typing_title, R.string.onb_typing_body)
    OptionCard(
        icon = Icons.Filled.Keyboard,
        title = R.string.onb_kb_title,
        body = R.string.onb_kb_body,
        badge = R.string.onb_recommended,
        on = p.keyboard,
    ) {
        if (p.keyboard) {
            OutlinedButton(actions.onPickKeyboard) { Text(stringResource(R.string.onb_kb_switch)) }
        } else {
            Text(
                stringResource(R.string.onb_kb_warning),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(actions.onOpenKeyboards) { Text(stringResource(R.string.onb_turn_on)) }
        }
    }
    OptionCard(
        icon = Icons.Filled.Accessibility,
        title = R.string.onb_a11y_title,
        body = R.string.onb_a11y_body,
        badge = null,
        on = p.accessibility,
    ) {
        if (!p.accessibility) {
            OutlinedButton({ disclosure = true }) { Text(stringResource(R.string.onb_turn_on)) }
        }
    }
    if (!p.accessibility && p.accessibilityRestriction != Restriction.NONE) {
        RestrictedCard(
            switchLabel = R.string.onb_restricted_a11y_switch,
            onTrySwitch = { disclosure = true },
            onOpenAppInfo = actions.onOpenAppInfo,
        )
    }
    if (!p.canType) Hint(R.string.onb_typing_none_note)
    if (disclosure) {
        AccessibilityDisclosure(
            onConfirm = {
                disclosure = false
                actions.onOpenAccessibility()
            },
            onDismiss = { disclosure = false },
        )
    }
}

/** Big tonal icon, headline and one short paragraph: the top of every page. */
@Composable
private fun Hero(icon: ImageVector, title: Int, body: Int) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(Modifier.size(64.dp), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.primaryContainer) {
            Box(contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(32.dp))
            }
        }
        Text(stringResource(title), style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(body), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun InfoRow(icon: ImageVector, text: Int) {
    ListItem(
        headlineContent = { Text(stringResource(text), style = MaterialTheme.typography.bodyMedium) },
        leadingContent = { Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
private fun DoneChip(text: Int) {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.CheckCircle, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.size(8.dp))
            Text(stringResource(text), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}

@Composable
private fun Hint(text: Int) {
    Text(stringResource(text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun SummaryRow(text: Int, ok: Boolean) {
    ListItem(
        headlineContent = { Text(stringResource(text)) },
        trailingContent = {
            Icon(
                if (ok) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                contentDescription = stringResource(if (ok) R.string.onb_state_on else R.string.onb_state_off),
                tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/** One way of typing: icon, title, a line of explanation, its state and its button. */
@Composable
private fun OptionCard(icon: ImageVector, title: Int, body: Int, badge: Int?, on: Boolean, button: @Composable () -> Unit) {
    SettingsGroup(inset = 0.dp) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text(stringResource(title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                when {
                    on -> Badge(R.string.onb_state_on, MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
                    badge != null -> Badge(badge, MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
                }
            }
            Text(stringResource(body), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            button()
        }
    }
}

@Composable
private fun Badge(text: Int, container: Color, content: Color) {
    Surface(shape = CircleShape, color = container) {
        Text(
            stringResource(text),
            style = MaterialTheme.typography.labelMedium,
            color = content,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

/**
 * Android greys out a special permission for apps installed from a file. The way through, as Android shows it: tap the
 * greyed switch once (this makes App info offer the menu item), then App info → ⋮ → Allow restricted settings, then
 * the switch again. Checked again every time the user comes back.
 */
@Composable
fun RestrictedCard(switchLabel: Int, onTrySwitch: () -> Unit, onOpenAppInfo: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.tertiaryContainer) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                stringResource(R.string.onb_restricted_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            Text(
                stringResource(R.string.onb_restricted_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            val steps = listOf(
                stringResource(R.string.onb_restricted_step1, stringResource(switchLabel)),
                stringResource(R.string.onb_restricted_step2),
                stringResource(R.string.onb_restricted_step3),
                stringResource(R.string.onb_restricted_step4),
            )
            steps.forEachIndexed { i, text ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Surface(Modifier.size(24.dp), shape = CircleShape, color = MaterialTheme.colorScheme.onTertiaryContainer) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                "${i + 1}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onTertiaryContainer)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onTrySwitch) { Text(stringResource(R.string.onb_restricted_try)) }
                Button(onOpenAppInfo) { Text(stringResource(R.string.onb_open_app_info)) }
            }
            Text(
                stringResource(R.string.onb_restricted_adb),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
        }
    }
}

/** What the accessibility service reads and why, before Android's own screen (Google Play's prominent-disclosure rule). */
@Composable
private fun AccessibilityDisclosure(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Accessibility, contentDescription = null) },
        title = { Text(stringResource(R.string.onb_disclosure_title)) },
        text = { Text(stringResource(R.string.onb_disclosure_body)) },
        confirmButton = { TextButton(onConfirm) { Text(stringResource(R.string.onb_disclosure_ok)) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.onb_not_now)) } },
    )
}

@Preview(showBackground = true)
@Composable
private fun OnboardingPreview() {
    val perms = PermissionState(mic = true, overlayRestriction = Restriction.LIKELY)
    OpenTalkTheme {
        OnboardingFrame(
            state = OnboardingUiState(perms = perms, steps = OnboardingLogic.steps(perms, false), page = 3),
            actions = OnboardingActions(),
            sttContent = { SttContent(SttUiState(), SttActions(), compact = true) },
        )
    }
}

/** Lets content with its own horizontal inset extend [by] past both sides of its parent's padding. */
private fun Modifier.bleedHorizontally(by: androidx.compose.ui.unit.Dp): Modifier = layout { measurable, constraints ->
    if (!constraints.hasBoundedWidth) {
        val placeable = measurable.measure(constraints)
        return@layout layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }
    val extra = by.roundToPx()
    val wide = constraints.maxWidth + 2 * extra
    val placeable = measurable.measure(constraints.copy(minWidth = wide, maxWidth = wide))
    layout(constraints.maxWidth, placeable.height) { placeable.place(-extra, 0) }
}
