package com.opentalk.android.service

import android.content.Context
import com.opentalk.android.OpenTalkApp
import com.opentalk.android.api.AppIconProvider
import com.opentalk.android.api.ConfigRepository
import com.opentalk.android.api.DictationController
import com.opentalk.android.api.OverlayHostProvider
import com.opentalk.android.bubble.ChoreographerFrames
import com.opentalk.android.bubble.FrameSource
import com.opentalk.android.bubble.OverlayWindows

/** What the service layer takes from the application graph. A seam so Robolectric tests run against fakes. */
interface BubbleDeps {
    val controller: DictationController
    val config: ConfigRepository
    val overlayHost: OverlayHostProvider
    val icons: AppIconProvider

    /** The overlay hosts of the bubble, the dismiss target and the menu (tests substitute a recording window manager). */
    /** Where the bubble's animation frames come from (tests drive them by hand). */
    val frames: FrameSource get() = ChoreographerFrames

    fun overlayWindows(appContext: Context): OverlayWindows = OverlayWindows(appContext, overlayHost)
}

/** Where the service, the tile, the receivers and the boot gate get their [BubbleDeps]. */
object BubbleServiceDeps {
    @Volatile
    var factory: (Context) -> BubbleDeps = { ctx ->
        val graph = (ctx.applicationContext as OpenTalkApp).graph
        object : BubbleDeps {
            override val controller get() = graph.controller
            override val config get() = graph.config
            override val overlayHost get() = graph.overlayHost
            override val icons get() = graph.icons
        }
    }

    fun get(ctx: Context): BubbleDeps = factory(ctx)
}
