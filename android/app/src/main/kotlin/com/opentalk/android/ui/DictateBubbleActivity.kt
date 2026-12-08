package com.opentalk.android.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Settings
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.opentalk.android.OpenTalkApp
import com.opentalk.android.R
import com.opentalk.android.engine.MicForegroundHolder
import com.opentalk.android.ime.ImeBridge
import com.opentalk.android.ime.MicButton
import com.opentalk.android.ime.VisibleUiMicForeground
import com.opentalk.android.ime.formatElapsed
import com.opentalk.android.model.DictationUiState
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.Input
import com.opentalk.android.model.ToastKind
import com.opentalk.android.model.UiPhase
import com.opentalk.android.util.Intents
import com.opentalk.android.util.Routes
import kotlinx.coroutines.flow.onStart

/**
 * The panel of the Android bubble: Android expands it when the user taps the bubble, over whatever app is open. It
 * records while it is visible (an activity in front has the microphone), shows the result and copies it; with the
 * OpenTalk keyboard selected, the keyboard types it when the user is back in the text field.
 */
class DictateBubbleActivity : ComponentActivity() {
    private val graph get() = (application as OpenTalkApp).graph
    private val mic by lazy { VisibleUiMicForeground(applicationContext) }
    private val openedAt = System.currentTimeMillis()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val cfg by graph.config.config.collectAsStateWithLifecycle()
            val state by graph.controller.state.collectAsStateWithLifecycle()
            var level by remember { mutableFloatStateOf(0f) }
            var last by remember { mutableStateOf<HistoryEntry?>(null) }
            LaunchedEffect(state.phase) {
                level = 0f
                if (state.phase == UiPhase.RECORDING) while (true) withFrameMillis { level = graph.controller.level.current().coerceIn(0f, 1f) }
            }
            LaunchedEffect(Unit) {
                graph.history.changes.onStart { emit(Unit) }.collect {
                    last = runCatching { graph.history.recentOk(1).firstOrNull() }.getOrNull()?.takeIf { it.ts >= openedAt }
                }
            }
            OpenTalkTheme(cfg.theme) {
                DictatePanel(
                    state = state,
                    level = level,
                    micGranted = mic.granted(),
                    lastText = last?.text,
                    keyboardWillType = ImeBridge.isCurrent(),
                    onMic = ::onMic,
                    onCancel = { graph.controller.dispatch(Input.Cancel) },
                    onCopy = { text -> graph.clipboard.setText(text, sensitive = true) },
                    onOpenApp = { Intents.openRoute(this, Routes.HOME) },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        MicForegroundHolder.visibleUi = mic
    }

    override fun onPause() {
        // Collapsing the bubble takes the microphone away: finish the dictation now instead of losing it.
        if (graph.controller.state.value.phase == UiPhase.RECORDING) graph.controller.dispatch(Input.Stop)
        if (MicForegroundHolder.visibleUi === mic) MicForegroundHolder.visibleUi = null
        super.onPause()
    }

    private fun onMic() {
        if (!mic.granted()) {
            Intents.openRoute(this, Routes.ONBOARDING) // Android asks for the microphone from the app's setup
            return
        }
        graph.controller.dispatch(Input.Toggle)
    }
}

@Composable
fun DictatePanel(
    state: DictationUiState,
    level: Float,
    micGranted: Boolean,
    lastText: String?,
    keyboardWillType: Boolean,
    onMic: () -> Unit,
    onCancel: () -> Unit,
    onCopy: (String) -> Unit,
    onOpenApp: () -> Unit,
    hint: Int = R.string.sb_hint,
    modifier: Modifier = Modifier.fillMaxSize(),
) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier, color = colors.surface) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                IconButton(onClick = onOpenApp) { Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.ime_open_app)) }
            }
            val toast = state.toast
            val (status, error) = when {
                !micGranted -> stringResource(R.string.ime_status_no_mic) to true
                toast != null && toast.kind is ToastKind.Error -> toast.title to true
                state.phase == UiPhase.PREPARING -> stringResource(R.string.ime_status_starting) to false
                state.phase == UiPhase.RECORDING -> stringResource(R.string.ime_status_listening, formatElapsed(state.elapsedMs)) to false
                state.phase == UiPhase.THINKING -> stringResource(R.string.ime_status_thinking) to false
                else -> stringResource(R.string.ime_status_idle) to false
            }
            Text(
                status,
                modifier = Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.titleMedium,
                color = if (error) colors.error else colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Box(Modifier.fillMaxWidth().height(140.dp), contentAlignment = Alignment.Center) {
                MicButton(state.phase, level, onClick = onMic)
                if (state.phase == UiPhase.RECORDING || state.phase == UiPhase.PREPARING) {
                    FilledTonalIconButton(onClick = onCancel, modifier = Modifier.align(Alignment.CenterEnd)) {
                        Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.ime_cancel))
                    }
                }
            }
            if (lastText != null) {
                Surface(shape = MaterialTheme.shapes.large, color = colors.surfaceContainer) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(lastText, style = MaterialTheme.typography.bodyLarge, maxLines = 6, overflow = TextOverflow.Ellipsis)
                        Text(
                            stringResource(if (keyboardWillType) R.string.sb_result_keyboard else R.string.sb_result_copied),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                        FilledTonalButton(onClick = { onCopy(lastText) }) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = null)
                            Text(stringResource(R.string.sb_copy), modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                }
            } else {
                Text(
                    stringResource(hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Preview(showBackground = true, heightDp = 420)
@Composable
private fun DictatePanelPreview() {
    OpenTalkTheme {
        DictatePanel(DictationUiState(), 0f, true, "Ship the release on Friday.", false, {}, {}, {}, {})
    }
}
