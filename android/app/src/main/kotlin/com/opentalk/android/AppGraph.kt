package com.opentalk.android

import android.app.Application
import com.opentalk.android.access.AccessibilityOverlayHost
import com.opentalk.android.access.AccessibilityTargetTracker
import com.opentalk.android.access.AccessibilityTextInserter
import com.opentalk.android.ime.ImeBridge
import com.opentalk.android.ime.RoutingTextInserter
import com.opentalk.android.access.AndroidClipboard
import com.opentalk.android.access.PackageAppIconProvider
import com.opentalk.android.api.AppIconProvider
import com.opentalk.android.api.AudioCapture
import com.opentalk.android.api.ClipboardWriter
import com.opentalk.android.api.ConfigRepository
import com.opentalk.android.api.CuePlayer
import com.opentalk.android.api.DictationController
import com.opentalk.android.api.Haptics
import com.opentalk.android.api.HistoryStore
import com.opentalk.android.api.HttpTransport
import com.opentalk.android.api.LlmClient
import com.opentalk.android.api.MediaFocus
import com.opentalk.android.api.MicDeviceLister
import com.opentalk.android.api.OnDeviceStt
import com.opentalk.android.api.OverlayHostProvider
import com.opentalk.android.api.SecretStore
import com.opentalk.android.api.SttService
import com.opentalk.android.api.TargetTracker
import com.opentalk.android.api.TextCore
import com.opentalk.android.api.TextInserter
import com.opentalk.android.api.TextPipeline
import com.opentalk.android.api.VadAnalyzer
import com.opentalk.android.audio.AndroidCuePlayer
import com.opentalk.android.audio.AndroidHaptics
import com.opentalk.android.audio.AudioFocusMediaFocus
import com.opentalk.android.audio.AudioRecordCapture
import com.opentalk.android.audio.KeyedMicCapture
import com.opentalk.android.audio.DefaultVadAnalyzer
import com.opentalk.android.audio.MicDevices
import com.opentalk.android.core.RustTextCore
import com.opentalk.android.data.AndroidKeystoreKeyProvider
import com.opentalk.android.data.FileConfigRepository
import com.opentalk.android.data.JsonlHistoryStore
import com.opentalk.android.data.KeystoreSecretStore
import com.opentalk.android.engine.DefaultDictationController
import com.opentalk.android.engine.MicForegroundHolder
import com.opentalk.android.llm.DefaultLlmClient
import com.opentalk.android.model.SystemClock
import com.opentalk.android.net.OkHttpTransport
import com.opentalk.android.ondevice.AndroidOnDeviceStt
import com.opentalk.android.stt.DefaultSttService
import com.opentalk.android.text.DefaultTextPipeline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * The ONLY place that wires implementations; constructor signatures are frozen (PLAN 4.9). Every member is lazy,
 * so a stub or a missing native library can never crash application start.
 */
class AppGraph(val app: Application) {
    val core: TextCore by lazy { RustTextCore(OpenTalkNative) }                                           // P1
    val secrets: SecretStore by lazy { KeystoreSecretStore(app.filesDir, AndroidKeystoreKeyProvider()) }  // P5
    val config: ConfigRepository by lazy { FileConfigRepository(app.filesDir, core) }                     // P5
    val history: HistoryStore by lazy { JsonlHistoryStore(app.filesDir) }                                 // P5
    val http: HttpTransport by lazy { OkHttpTransport() }                                                 // P2
    val stt: SttService by lazy { DefaultSttService(http, secrets, core) }                                // P2
    val llm: LlmClient by lazy { DefaultLlmClient(http, secrets) { core.registries() } }                                        // P3
    val text: TextPipeline by lazy { DefaultTextPipeline(core, llm) }                                     // P3
    val capture: AudioCapture by lazy { KeyedMicCapture(AudioRecordCapture(app), config, micDevices) }                                         // P4
    val vad: VadAnalyzer by lazy { DefaultVadAnalyzer() }                                                 // P4
    val cues: CuePlayer by lazy { AndroidCuePlayer(app) }                                                 // P4
    val haptics: Haptics by lazy { AndroidHaptics(app, config) }                                          // P4
    val mediaFocus: MediaFocus by lazy { AudioFocusMediaFocus(app) }                                      // P4
    val onDevice: OnDeviceStt by lazy { AndroidOnDeviceStt(app) }                                         // P4
    val micDevices: MicDeviceLister by lazy { MicDevices(app) }                                           // P4
    val clipboard: ClipboardWriter by lazy { AndroidClipboard(app) }                                      // P7
    val targets: TargetTracker by lazy { AccessibilityTargetTracker() }                                   // P7 (reads AccessibilityBridge)
    // The voice keyboard types when it is on screen; otherwise accessibility (which copies when it is off).
    val inserter: TextInserter by lazy { RoutingTextInserter(ImeBridge, AccessibilityTextInserter(clipboard)) }
    val icons: AppIconProvider by lazy { PackageAppIconProvider(app) }                                    // P7
    val systemBubble: com.opentalk.android.bubble.SystemBubble by lazy { com.opentalk.android.bubble.SystemBubble(app) }
    val overlayHost: OverlayHostProvider = AccessibilityOverlayHost                                       // P7 (object over AccessibilityBridge)
    val controller: DictationController by lazy {                                                         // P5
        DefaultDictationController(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            config = config,
            secrets = secrets,
            history = history,
            stt = stt,
            llm = llm,
            text = text,
            capture = capture,
            vad = vad,
            cues = cues,
            haptics = haptics,
            mediaFocus = mediaFocus,
            onDevice = onDevice,
            targets = targets,
            inserter = inserter,
            clipboard = clipboard,
            micForeground = MicForegroundHolder,
            clock = SystemClock,
        )
    }
}
