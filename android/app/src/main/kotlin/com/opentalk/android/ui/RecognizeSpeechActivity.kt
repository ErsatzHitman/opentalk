package com.opentalk.android.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.opentalk.android.OpenTalkApp
import com.opentalk.android.R
import com.opentalk.android.engine.MicForegroundHolder
import com.opentalk.android.ime.SpeechRequest
import com.opentalk.android.ime.SpeechRequests
import com.opentalk.android.ime.VisibleUiMicForeground
import com.opentalk.android.model.Input
import com.opentalk.android.model.UiPhase
import com.opentalk.android.util.Intents
import com.opentalk.android.util.Routes

/**
 * OpenTalk as Android's speech input (`RecognizerIntent.ACTION_RECOGNIZE_SPEECH`), the way FUTO Voice Input and
 * Transcribro plug in: any app's or keyboard's microphone button opens this sheet, which starts listening at once and
 * returns the text in `EXTRA_RESULTS`. A visible activity has the microphone, so no overlay, accessibility or restricted
 * setting is involved.
 */
class RecognizeSpeechActivity : ComponentActivity() {
    private val graph get() = (application as OpenTalkApp).graph
    private val mic by lazy { VisibleUiMicForeground(applicationContext) }
    private var request: SpeechRequest? = null
    private var micGranted by mutableStateOf(false)
    private val openedAt = System.currentTimeMillis()

    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        micGranted = granted
        if (granted) start() else finishWith(null)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val req = SpeechRequest(callingPackage) { text -> runOnUiThread { finishWith(text) } }
        request = req
        SpeechRequests.active = req
        micGranted = mic.granted()
        setContent {
            val cfg by graph.config.config.collectAsStateWithLifecycle()
            val state by graph.controller.state.collectAsStateWithLifecycle()
            var level by remember { mutableFloatStateOf(0f) }
            // With "auto-paste" off the dictation is never inserted, only recorded: take it from the history then.
            LaunchedEffect(Unit) {
                graph.history.changes.collect {
                    val last = runCatching { graph.history.recentOk(1).firstOrNull() }.getOrNull()
                    if (last != null && last.ts >= openedAt) finishWith(last.text)
                }
            }
            LaunchedEffect(state.phase) {
                level = 0f
                if (state.phase == UiPhase.RECORDING) while (true) withFrameMillis { level = graph.controller.level.current().coerceIn(0f, 1f) }
            }
            OpenTalkTheme(cfg.theme) {
                // A bottom sheet over a dim scrim; tapping outside cancels, like the system voice dialogs.
                Box(
                    Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.32f))
                        .clickable(remember { MutableInteractionSource() }, indication = null) { finishWith(null) },
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Box(
                        Modifier.fillMaxWidth().heightIn(max = 460.dp)
                            .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                            .clickable(remember { MutableInteractionSource() }, indication = null) {},
                    ) {
                        DictatePanel(
                            state = state,
                            level = level,
                            micGranted = micGranted,
                            lastText = null,
                            keyboardWillType = false,
                            onMic = ::onMic,
                            onCancel = { graph.controller.dispatch(Input.Cancel) },
                            onCopy = {},
                            onOpenApp = { Intents.openRoute(this@RecognizeSpeechActivity, Routes.HOME) },
                            hint = R.string.rs_hint,
                            modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
                        )
                    }
                }
            }
        }
        if (savedInstanceState == null) {
            if (micGranted) start() else askMic.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onResume() {
        super.onResume()
        MicForegroundHolder.visibleUi = mic
    }

    override fun onPause() {
        // Leaving takes the microphone away: finish the dictation now so its text still comes back.
        if (graph.controller.state.value.phase == UiPhase.RECORDING) graph.controller.dispatch(Input.Stop)
        if (MicForegroundHolder.visibleUi === mic) MicForegroundHolder.visibleUi = null
        super.onPause()
    }

    override fun onDestroy() {
        if (SpeechRequests.active === request) SpeechRequests.active = null
        super.onDestroy()
    }

    private fun start() {
        if (graph.controller.state.value.phase == UiPhase.IDLE) graph.controller.dispatch(Input.Toggle)
    }

    private fun onMic() {
        if (!micGranted) askMic.launch(Manifest.permission.RECORD_AUDIO) else graph.controller.dispatch(Input.Toggle)
    }

    private fun finishWith(text: String?) {
        if (isFinishing) return
        if (SpeechRequests.active === request) SpeechRequests.active = null
        if (text.isNullOrBlank()) {
            val phase = graph.controller.state.value.phase
            if (phase == UiPhase.RECORDING || phase == UiPhase.PREPARING) graph.controller.dispatch(Input.Cancel)
            setResult(Activity.RESULT_CANCELED)
        } else {
            setResult(
                Activity.RESULT_OK,
                Intent()
                    .putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf(text.trim()))
                    .putExtra(RecognizerIntent.EXTRA_CONFIDENCE_SCORES, floatArrayOf(1f)),
            )
        }
        finish()
    }
}
