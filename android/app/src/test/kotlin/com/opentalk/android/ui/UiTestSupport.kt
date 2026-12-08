package com.opentalk.android.ui

import com.opentalk.android.core.CoreJson
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.OtConfig
import com.opentalk.android.testing.FakeClipboardWriter
import com.opentalk.android.testing.FakeClock
import com.opentalk.android.testing.FakeConfigRepository
import com.opentalk.android.testing.FakeDictationController
import com.opentalk.android.testing.FakeHistoryStore
import com.opentalk.android.testing.FakeLlmClient
import com.opentalk.android.testing.FakeMicDeviceLister
import com.opentalk.android.testing.FakeOnDeviceStt
import com.opentalk.android.testing.FakeSecretStore
import com.opentalk.android.testing.FakeSttService
import com.opentalk.android.testing.FakeTargetTracker
import com.opentalk.android.testing.FakeTextCore
import com.opentalk.android.testing.FakeTextInserter
import com.opentalk.android.testing.FakeTextPipeline
import com.opentalk.android.ui.onboarding.PermissionChecker
import com.opentalk.android.ui.onboarding.PermissionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.encodeToString
import org.junit.After
import org.junit.Before

class FakePermissionChecker(var state: PermissionState = PermissionState()) : PermissionChecker {
    override fun read(): PermissionState = state
}

class FakeBubbleLauncher : BubbleLauncher {
    var starts = 0
        private set
    var stops = 0
        private set

    override fun start() {
        starts++
    }

    override fun stop() {
        stops++
    }
}

class FakeSampleLoader(private val bytes: ByteArray = byteArrayOf(1, 2, 3)) : SampleLoader {
    override suspend fun load(): ByteArray = bytes
}

class FakeClipboardReader(var text: String? = null) : ClipboardReader {
    override fun readText(): String? = text
}

/** Every dependency of the UI as a fake, plus the [UiDeps] built from them. */
class UiHarness(
    initial: OtConfig = OtConfig(),
    entries: List<HistoryEntry> = emptyList(),
    permissions: PermissionState = PermissionState(),
) {
    val configRepo = FakeConfigRepository(initial)
    val secrets = FakeSecretStore()
    val history = FakeHistoryStore(entries)
    val core = FakeTextCore()
    val stt = FakeSttService()
    val onDevice = FakeOnDeviceStt()
    val text = FakeTextPipeline()
    val llm = FakeLlmClient()
    val controller = FakeDictationController()
    val mic = FakeMicDeviceLister()
    val inserter = FakeTextInserter()
    val clipboard = FakeClipboardWriter()
    val clipboardReader = FakeClipboardReader()
    val targets = FakeTargetTracker()
    val perms = FakePermissionChecker(permissions)
    val bubble = FakeBubbleLauncher()
    val sample = FakeSampleLoader()
    val clock = FakeClock()
    var leftoversDeleted = 0
    var leftoversOk = true

    fun deps(
        config: com.opentalk.android.api.ConfigRepository = configRepo,
        secrets: com.opentalk.android.api.SecretStore = this.secrets,
        history: com.opentalk.android.api.HistoryStore = this.history,
    ): UiDeps = UiDeps(
        config = config,
        secrets = secrets,
        history = history,
        core = core,
        stt = stt,
        onDevice = onDevice,
        text = text,
        controller = controller,
        micDevices = mic,
        inserter = inserter,
        clipboard = clipboard,
        clipboardReader = clipboardReader,
        targets = targets,
        permissions = perms,
        bubble = bubble,
        sample = sample,
        versionName = "0.0-test",
        clock = clock,
        offsetOf = { 0L },
        computeDispatcher = Dispatchers.Unconfined,
        ioDispatcher = Dispatchers.Unconfined,
        deleteLeftovers = { leftoversDeleted++; leftoversOk },
    )

    /** The config as it would be after an app restart: serialised and parsed again. */
    fun restarted(): OtConfig = CoreJson.json.decodeFromString<OtConfig>(CoreJson.json.encodeToString(configRepo.snapshot()))
}

/** Base class for tests that build view models: `viewModelScope` needs a Main dispatcher. */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class ViewModelTest {
    @Before
    fun installMain() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun removeMain() {
        Dispatchers.resetMain()
    }
}
