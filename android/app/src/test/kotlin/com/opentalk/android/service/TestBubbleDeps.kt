package com.opentalk.android.service

import android.content.Context
import android.view.WindowManager
import com.opentalk.android.api.AppIconProvider
import com.opentalk.android.api.ConfigRepository
import com.opentalk.android.api.DictationController
import com.opentalk.android.api.OverlayHostProvider
import com.opentalk.android.bubble.FrameSource
import com.opentalk.android.bubble.ManualFrames
import com.opentalk.android.bubble.OverlayWindows
import com.opentalk.android.model.OtConfig
import com.opentalk.android.testing.FakeAppIconProvider
import com.opentalk.android.testing.FakeConfigRepository
import com.opentalk.android.testing.FakeDictationController
import com.opentalk.android.testing.FakeOverlayHostProvider

/** [BubbleDeps] over the test fakes; the window manager is the recording one so tests see every window. */
class TestBubbleDeps(app: Context, config: OtConfig = OtConfig()) : BubbleDeps {
    val fakeController = FakeDictationController()
    val fakeConfig = FakeConfigRepository(config)
    val fakeHost = FakeOverlayHostProvider(connected = false, context = app)
    val wm = FakeWindowManager(app.getSystemService(Context.WINDOW_SERVICE) as WindowManager, delegate = true).also { it.autoLayout = true }
    var canDraw = true
    val manualFrames = ManualFrames()

    override val controller: DictationController get() = fakeController
    override val config: ConfigRepository get() = fakeConfig
    override val overlayHost: OverlayHostProvider get() = fakeHost
    override val icons: AppIconProvider = FakeAppIconProvider()
    override val frames: FrameSource get() = manualFrames

    override fun overlayWindows(appContext: Context): OverlayWindows =
        OverlayWindows(appContext, fakeHost, canDrawOverlays = { canDraw }, windowManagerOf = { wm })

    fun install() {
        BubbleServiceDeps.factory = { this }
    }
}
