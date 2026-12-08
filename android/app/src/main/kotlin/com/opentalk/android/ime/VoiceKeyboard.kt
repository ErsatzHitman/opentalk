package com.opentalk.android.ime

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.KeyboardReturn
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.SpaceBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.opentalk.android.R
import com.opentalk.android.api.ConfigRepository
import com.opentalk.android.api.DictationController
import com.opentalk.android.model.DictationUiState
import com.opentalk.android.model.ToastKind
import com.opentalk.android.model.UiPhase
import com.opentalk.android.ui.OpenTalkTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class KeyboardActions(
    val onMic: () -> Unit = {},
    val onCancel: () -> Unit = {},
    val onDelete: () -> Unit = {},
    val onSpace: () -> Unit = {},
    val onEnter: () -> Unit = {},
    val onSwitchKeyboard: () -> Unit = {},
    val onPickKeyboard: () -> Unit = {},
    val onOpenApp: () -> Unit = {},
)

/** The keyboard panel: status line, one big microphone button, and the few keys a voice keyboard needs. */
@Composable
fun VoiceKeyboard(
    controller: DictationController,
    config: ConfigRepository,
    micGranted: () -> Boolean,
    actions: KeyboardActions,
) {
    val cfg by config.config.collectAsStateWithLifecycle()
    val state by controller.state.collectAsStateWithLifecycle()
    var level by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(state.phase) {
        level = 0f
        if (state.phase == UiPhase.RECORDING) {
            while (true) withFrameMillis { level = controller.level.current().coerceIn(0f, 1f) }
        }
    }
    OpenTalkTheme(cfg.theme) {
        VoiceKeyboardContent(state = state, level = level, micGranted = micGranted(), actions = actions)
    }
}

@Composable
fun VoiceKeyboardContent(state: DictationUiState, level: Float, micGranted: Boolean, actions: KeyboardActions) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surfaceContainer, contentColor = colors.onSurface) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            // Top row: open the app · status · back to the other keyboard
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = actions.onOpenApp) {
                    Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.ime_open_app))
                }
                StatusLine(state, micGranted, Modifier.weight(1f))
                Box(
                    Modifier.size(48.dp).pointerInput(Unit) {
                        detectTapGestures(onTap = { actions.onSwitchKeyboard() }, onLongPress = { actions.onPickKeyboard() })
                    }.semantics(mergeDescendants = true) {
                        role = Role.Button
                        onClick { actions.onSwitchKeyboard(); true }
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Keyboard, contentDescription = stringResource(R.string.ime_switch_keyboard))
                }
            }
            // Middle: the microphone
            Box(Modifier.fillMaxWidth().height(148.dp), contentAlignment = Alignment.Center) {
                MicButton(state.phase, level, onClick = actions.onMic)
                if (state.phase == UiPhase.RECORDING || state.phase == UiPhase.PREPARING) {
                    FilledTonalIconButton(
                        onClick = actions.onCancel,
                        modifier = Modifier.align(Alignment.CenterEnd).padding(end = 24.dp),
                    ) { Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.ime_cancel)) }
                }
            }
            // Bottom: delete · space · enter
            Row(
                Modifier.fillMaxWidth().padding(bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RepeatKey(onRepeat = actions.onDelete) {
                    Icon(Icons.AutoMirrored.Filled.Backspace, contentDescription = stringResource(R.string.ime_delete))
                }
                FilledTonalButton(onClick = actions.onSpace, modifier = Modifier.weight(1f).height(52.dp)) {
                    Icon(Icons.Filled.SpaceBar, contentDescription = stringResource(R.string.ime_space))
                }
                FilledTonalIconButton(onClick = actions.onEnter, modifier = Modifier.size(width = 64.dp, height = 52.dp)) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardReturn, contentDescription = stringResource(R.string.ime_enter))
                }
            }
        }
    }
}

@Composable
private fun StatusLine(state: DictationUiState, micGranted: Boolean, modifier: Modifier = Modifier) {
    val toast = state.toast
    val (text, isError) = when {
        !micGranted -> stringResource(R.string.ime_status_no_mic) to true
        toast != null -> toast.title to (toast.kind is ToastKind.Error)
        state.phase == UiPhase.PREPARING -> stringResource(R.string.ime_status_starting) to false
        state.phase == UiPhase.RECORDING -> stringResource(R.string.ime_status_listening, formatElapsed(state.elapsedMs)) to false
        state.phase == UiPhase.THINKING -> stringResource(R.string.ime_status_thinking) to false
        else -> stringResource(R.string.ime_status_idle) to false
    }
    Text(
        text,
        modifier = modifier.padding(horizontal = 8.dp),
        style = MaterialTheme.typography.titleSmall,
        color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

internal fun formatElapsed(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}

@Composable
internal fun MicButton(phase: UiPhase, level: Float, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val recording = phase == UiPhase.RECORDING
    val halo by animateFloatAsState(if (recording) 1f + level * 0.45f else 1f, spring(stiffness = 400f), label = "halo")
    Box(contentAlignment = Alignment.Center) {
        if (recording) {
            Surface(Modifier.size(96.dp).scale(halo), shape = CircleShape, color = colors.primary.copy(alpha = 0.18f)) {}
        }
        Surface(
            onClick = onClick,
            enabled = phase != UiPhase.THINKING,
            modifier = Modifier.size(84.dp),
            shape = CircleShape,
            color = if (recording) colors.primary else colors.primaryContainer,
            contentColor = if (recording) colors.onPrimary else colors.onPrimaryContainer,
            shadowElevation = 2.dp,
        ) {
            Box(contentAlignment = Alignment.Center) {
                when (phase) {
                    UiPhase.THINKING -> CircularProgressIndicator(Modifier.size(36.dp), strokeWidth = 3.dp)
                    UiPhase.RECORDING -> Icon(
                        Icons.Filled.Stop,
                        contentDescription = stringResource(R.string.ime_stop),
                        modifier = Modifier.size(36.dp),
                    )
                    else -> Icon(Icons.Filled.Mic, contentDescription = stringResource(R.string.ime_speak), modifier = Modifier.size(36.dp))
                }
            }
        }
    }
}

/** A key that fires once on press and then repeats while held (delete). */
@Composable
private fun RepeatKey(onRepeat: () -> Unit, content: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    Surface(
        modifier = Modifier.size(width = 64.dp, height = 52.dp).semantics(mergeDescendants = true) {
            role = Role.Button
            onClick { onRepeat(); true }
        }.pointerInput(onRepeat) {
            awaitEachGesture {
                awaitFirstDown()
                onRepeat()
                val repeat = scope.launch {
                    delay(400)
                    while (true) {
                        onRepeat()
                        delay(60)
                    }
                }
                waitForUpOrCancellation()
                repeat.cancel()
            }
        },
        shape = CircleShape,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            content()
        }
    }
}
