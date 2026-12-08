package com.opentalk.android.util

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.opentalk.android.service.BubbleService
import com.opentalk.android.ui.MainActivity

/** Screens `MainActivity` can open (PLAN 4.11); the `Toast.action` deep links and `Intents.openRoute` use these. */
object Routes {
    const val HOME = "home"
    const val ONBOARDING = "onboarding"
    const val STT = "stt"
    const val CLEANUP = "cleanup"
    const val DICTIONARY = "dictionary"
    const val SNIPPETS = "snippets"
    const val HISTORY = "history"
    const val PREFS = "prefs"
    const val PRIVACY = "privacy"
    const val ABOUT = "about"

    /** Nav patterns of the two parameterised routes. */
    const val SNIPPET_PATTERN = "snippet/{index}"
    const val HISTORY_ENTRY_PATTERN = "history/{id}"

    fun snippet(i: Int): String = "snippet/$i"
    fun historyEntry(id: Long): String = "history/$id"
}

/** Action strings, extra keys and the two helpers that start components. */
object Intents {
    private const val PREFIX = "com.opentalk.android.action."

    const val ACTION_TOGGLE = PREFIX + "TOGGLE"
    const val ACTION_PROMOTE_MIC = PREFIX + "PROMOTE_MIC"
    const val ACTION_CANCEL = PREFIX + "CANCEL"
    const val ACTION_RETRY = PREFIX + "RETRY"
    const val ACTION_HIDE = PREFIX + "HIDE"
    const val ACTION_SHOW = PREFIX + "SHOW"
    const val ACTION_QUIT = PREFIX + "QUIT"

    /** String extra: one of [Routes]. */
    const val EXTRA_ROUTE = "com.opentalk.android.extra.ROUTE"

    /** Starts [BubbleService] with [ACTION_PROMOTE_MIC] as a foreground service (PLAN 12.3 path 2a/2c). */
    fun promoteMic(ctx: Context) {
        ContextCompat.startForegroundService(ctx, Intent(ctx, BubbleService::class.java).setAction(ACTION_PROMOTE_MIC))
    }

    /** Opens `MainActivity` at [route] (a [Routes] constant), reusing a running instance. */
    fun openRoute(ctx: Context, route: String) {
        ctx.startActivity(openRouteIntent(ctx, route))
    }

    /** The intent [openRoute] starts; also used as the `PendingIntent` target of notification fallbacks. */
    fun openRouteIntent(ctx: Context, route: String): Intent =
        Intent(ctx, MainActivity::class.java)
            .putExtra(EXTRA_ROUTE, route)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
}
