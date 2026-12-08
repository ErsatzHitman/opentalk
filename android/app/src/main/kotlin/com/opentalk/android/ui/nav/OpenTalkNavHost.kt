package com.opentalk.android.ui.nav

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.opentalk.android.ui.cleanup.CleanupScreen
import com.opentalk.android.ui.dictionary.DictionaryScreen
import com.opentalk.android.ui.dictionary.SnippetEditorScreen
import com.opentalk.android.ui.dictionary.SnippetsScreen
import com.opentalk.android.ui.history.HistoryEntryScreen
import com.opentalk.android.ui.history.HistoryScreen
import com.opentalk.android.ui.home.HomeScreen
import com.opentalk.android.ui.onboarding.OnboardingScreen
import com.opentalk.android.ui.prefs.AboutScreen
import com.opentalk.android.ui.prefs.PreferencesScreen
import com.opentalk.android.ui.prefs.PrivacyScreen
import com.opentalk.android.ui.stt.SttScreen
import com.opentalk.android.util.OtLog
import com.opentalk.android.util.Routes

/** Index argument of [Routes.SNIPPET_PATTERN] that opens the editor for a new snippet. */
const val NEW_SNIPPET_INDEX = -1

/**
 * Navigation graph over the frozen [Routes]. [pendingRoute] is a deep link from `Intents.EXTRA_ROUTE` (a toast, a
 * notification or the first-run wizard); it is opened once and then reported through [onRouteHandled].
 */
@Composable
fun OpenTalkNavHost(
    pendingRoute: String?,
    onRouteHandled: () -> Unit,
    modifier: Modifier = Modifier,
    navController: NavHostController = rememberNavController(),
) {
    LaunchedEffect(pendingRoute) {
        if (pendingRoute != null) {
            navController.openRoute(pendingRoute)
            onRouteHandled()
        }
    }
    NavHost(navController = navController, startDestination = Routes.HOME, modifier = modifier) {
        composable(Routes.HOME) {
            HomeScreen(
                onNavigate = navController::openRoute,
                onOpenEntry = { navController.openRoute(Routes.historyEntry(it)) },
            )
        }
        composable(Routes.ONBOARDING) {
            OnboardingScreen(onBack = navController::popBackStackOrHome, onDone = navController::popBackStackOrHome)
        }
        composable(Routes.STT) { SttScreen(onBack = navController::popBackStackOrHome) }
        composable(Routes.CLEANUP) { CleanupScreen(onBack = navController::popBackStackOrHome) }
        composable(Routes.DICTIONARY) {
            DictionaryScreen(onBack = navController::popBackStackOrHome, onOpenSnippets = { navController.openRoute(Routes.SNIPPETS) })
        }
        composable(Routes.SNIPPETS) {
            SnippetsScreen(
                onBack = navController::popBackStackOrHome,
                onOpen = { navController.openRoute(Routes.snippet(it)) },
                onNew = { navController.openRoute(Routes.snippet(NEW_SNIPPET_INDEX)) },
            )
        }
        composable(Routes.SNIPPET_PATTERN, arguments = listOf(navArgument("index") { type = NavType.IntType })) { entry ->
            SnippetEditorScreen(index = entry.arguments?.getInt("index") ?: NEW_SNIPPET_INDEX, onBack = navController::popBackStackOrHome)
        }
        composable(Routes.HISTORY) {
            HistoryScreen(
                onBack = navController::popBackStackOrHome,
                onOpenEntry = { navController.openRoute(Routes.historyEntry(it)) },
                onOpenPrivacy = { navController.openRoute(Routes.PRIVACY) },
            )
        }
        composable(Routes.HISTORY_ENTRY_PATTERN, arguments = listOf(navArgument("id") { type = NavType.LongType })) { entry ->
            HistoryEntryScreen(entryId = entry.arguments?.getLong("id") ?: 0L, onBack = navController::popBackStackOrHome)
        }
        composable(Routes.PREFS) { PreferencesScreen(onBack = navController::popBackStackOrHome) }
        composable(Routes.PRIVACY) { PrivacyScreen(onBack = navController::popBackStackOrHome) }
        composable(Routes.ABOUT) { AboutScreen(onBack = navController::popBackStackOrHome) }
    }
}

/**
 * Opens [route] on top of Home. Home itself pops back to the root; an unknown route (a stale notification or a
 * hand-built intent) is ignored instead of crashing.
 */
fun NavHostController.openRoute(route: String) {
    if (route == Routes.HOME) {
        popBackStack(Routes.HOME, inclusive = false)
        return
    }
    try {
        navigate(route) { launchSingleTop = true }
    } catch (e: IllegalArgumentException) {
        OtLog.w("OpenTalkNavHost", "unknown route ignored")
    }
}

fun NavHostController.popBackStackOrHome() {
    if (!popBackStack()) openRoute(Routes.HOME)
}
