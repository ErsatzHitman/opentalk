package com.opentalk.android.ui

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.opentalk.android.AppGraph
import com.opentalk.android.BuildConfig
import com.opentalk.android.api.ClipboardWriter
import com.opentalk.android.api.ConfigRepository
import com.opentalk.android.api.DictationController
import com.opentalk.android.api.HistoryStore
import com.opentalk.android.api.MicDeviceLister
import com.opentalk.android.api.OnDeviceStt
import com.opentalk.android.api.SecretStore
import com.opentalk.android.api.SttService
import com.opentalk.android.api.TargetTracker
import com.opentalk.android.api.TextCore
import com.opentalk.android.api.TextInserter
import com.opentalk.android.api.TextPipeline
import com.opentalk.android.model.Clock
import com.opentalk.android.model.SystemClock
import com.opentalk.android.service.BubbleService
import com.opentalk.android.ui.history.TimeFormat
import com.opentalk.android.ui.onboarding.AndroidPermissionChecker
import com.opentalk.android.ui.onboarding.PermissionChecker
import com.opentalk.android.util.Intents
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Starts and stops the bubble service from the UI (a seam, so the view models are JVM-testable). */
interface BubbleLauncher {
    /** Starts the service as a foreground service and promotes it to the microphone type (PLAN 12.3 path 2a). */
    fun start()

    /** Asks the running service to quit (`ACTION_QUIT`). */
    fun stop()
}

/**
 * Android's own floating bubble (notification bubbles, Android 11+): needs no restricted setting. A seam so the view
 * models are JVM-testable; the production one is `bubble.SystemBubble`.
 */
interface SystemBubbleControl {
    val supported: Boolean

    /** The user turned the Android bubble on in OpenTalk. */
    fun isOn(): Boolean

    /** Android will show it: notifications allowed and the app's Bubbles setting is not "None". */
    fun allowed(): Boolean

    /** Turns it on and posts it; true when Android will show it, false when [settingsIntent] must be opened first. */
    fun turnOn(): Boolean

    fun turnOff()

    /**
     * Shows the bubble again if it is on and allowed but Android is not showing it as a bubble: a bubble posted before
     * the user allowed bubbles stays a plain notification until it is posted again. Called whenever a screen resumes.
     */
    fun sync() {}

    /** Where the user allows notifications or bubbles for OpenTalk. */
    fun settingsIntent(): android.content.Intent
}

object NoSystemBubble : SystemBubbleControl {
    override val supported = false
    override fun isOn() = false
    override fun allowed() = false
    override fun turnOn() = false
    override fun turnOff() {}
    override fun settingsIntent() = android.content.Intent()
}

/** Reads the clipboard for "Import from clipboard" (user-initiated, app in the foreground). */
fun interface ClipboardReader {
    fun readText(): String?
}

/** Loads the bundled sample recording (`assets/sample_tts.wav`) for "Test transcription". */
fun interface SampleLoader {
    suspend fun load(): ByteArray
}

class AndroidClipboardReader(private val context: Context) : ClipboardReader {
    override fun readText(): String? {
        val manager = context.getSystemService(ClipboardManager::class.java) ?: return null
        val item = manager.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return null
        return item.coerceToText(context)?.toString()
    }
}

class AndroidBubbleLauncher(private val context: Context) : BubbleLauncher {
    override fun start() {
        Intents.promoteMic(context)
    }

    override fun stop() {
        context.startService(Intent(context, BubbleService::class.java).setAction(Intents.ACTION_QUIT))
    }
}

class AssetSampleLoader(private val context: Context) : SampleLoader {
    override suspend fun load(): ByteArray = withContext(Dispatchers.IO) {
        context.assets.open(SAMPLE_ASSET).use { it.readBytes() }
    }

    private companion object {
        const val SAMPLE_ASSET = "sample_tts.wav"
    }
}

/**
 * Everything the screens' view models consume (PLAN 16, Package 8 "Consumes"), gathered in one object so a
 * test can build any view model from fakes. [AppGraph.toUiDeps] is the production wiring.
 */
class UiDeps(
    val config: ConfigRepository,
    val secrets: SecretStore,
    val history: HistoryStore,
    val core: TextCore,
    val stt: SttService,
    val onDevice: OnDeviceStt,
    val text: TextPipeline,
    val controller: DictationController,
    val micDevices: MicDeviceLister,
    val inserter: TextInserter,
    val clipboard: ClipboardWriter,
    val clipboardReader: ClipboardReader,
    val targets: TargetTracker,
    val permissions: PermissionChecker,
    val bubble: BubbleLauncher,
    val sample: SampleLoader,
    val versionName: String,
    val clock: Clock = SystemClock,
    val offsetOf: (Long) -> Long = TimeFormat.systemOffsetOf(),
    /** Where state is derived off the main thread (secret decrypts, preflight). Tests pass an unconfined one. */
    val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** Where blocking storage calls of UI actions run (secret writes fsync a file). Tests pass an unconfined one. */
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Deletes `*.bad` / `*.tmp` leftovers for "Reset app data"; false when one could not be deleted. */
    val deleteLeftovers: () -> Boolean = { true },
    val systemBubble: SystemBubbleControl = NoSystemBubble,
)

fun AppGraph.toUiDeps(): UiDeps {
    val application: Application = app
    return UiDeps(
        config = config,
        secrets = secrets,
        history = history,
        core = core,
        stt = stt,
        onDevice = onDevice,
        text = text,
        controller = controller,
        micDevices = micDevices,
        inserter = inserter,
        clipboard = clipboard,
        clipboardReader = AndroidClipboardReader(application),
        targets = targets,
        permissions = AndroidPermissionChecker(application, overlayHost, systemBubble),
        bubble = AndroidBubbleLauncher(application),
        sample = AssetSampleLoader(application),
        versionName = BuildConfig.VERSION_NAME,
        deleteLeftovers = { com.opentalk.android.data.AppDataFiles.deleteLeftovers(application.filesDir) },
        systemBubble = systemBubble,
    )
}

/** Provided by [MainActivity]; previews never read it (they draw the stateless content composables). */
val LocalUiDeps = staticCompositionLocalOf<UiDeps> { error("UiDeps is not provided") }

/** Creates (or reuses, per back-stack entry) a view model built from the [UiDeps]. */
@Composable
inline fun <reified VM : ViewModel> uiViewModel(key: String? = null, crossinline create: (UiDeps) -> VM): VM {
    val deps = LocalUiDeps.current
    return viewModel(key = key, factory = viewModelFactory { initializer { create(deps) } })
}

