package dev.rmng.watch.wear.ui

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.wear.compose.foundation.hierarchicalFocusGroup
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavType
import androidx.navigation.navArgument
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import dev.rmng.watch.wear.ui.motion.ExpandOrigin
import dev.rmng.watch.wear.ui.motion.ExpandingOverlay
import dev.rmng.watch.wear.ui.motion.LocalExpandOrigin
import dev.rmng.watch.wear.ui.motion.coveredBy

/** Routes. Ids are URI encoded into the path. */
private object Routes {
    const val FLEET = "fleet"
    const val CLONE = "clone/{id}"
    /** [WAITING] true: open the clone's one waiting session as soon as the list shows it. */
    const val SESSIONS = "sessions/{id}?waiting={waiting}"
    const val WAITING = "waiting"
    const val SESSION = "session/{id}/{sid}"
    const val CHAT = "chat/{id}"
    const val SHOT = "shot/{id}"
    const val USAGE = "usage"
    const val SETTINGS = "settings"
    const val QUICK = "quick"
    const val QUICK_EDIT = "quick/{index}"

    fun clone(id: String) = "clone/${e(id)}"
    fun sessions(id: String, openWaiting: Boolean = false) = "sessions/${e(id)}" + if (openWaiting) "?waiting=true" else ""
    fun chat(id: String) = "chat/${e(id)}"
    fun shot(id: String) = "shot/${e(id)}"
    fun quickEdit(i: Int) = "quick/$i"

    private fun e(s: String): String = Uri.encode(s)
}

/** A path argument. Navigation decodes it. */
private fun NavBackStackEntry.arg(name: String): String = arguments?.getString(name) ?: ""

@Composable
fun WearNav() {
    val nav = rememberSwipeDismissableNavController()
    val origin = remember { ExpandOrigin() }
    CompositionLocalProvider(LocalExpandOrigin provides origin) {
        SwipeDismissableNavHost(navController = nav, startDestination = Routes.FLEET) {
            composable(Routes.FLEET) {
                // A clone opens over the fleet, grown from its card, and closes back into it.
                var open by rememberSaveable { mutableStateOf<String?>(null) }
                // The fleet holds still only while the clone fully covers it, so it moves again
                // as soon as a back gesture starts to show it.
                val hidden by remember { derivedStateOf { origin.cover >= 0.999f } }
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().hierarchicalFocusGroup(active = open == null).coveredBy(origin)) {
                        FleetScreen(
                            onClone = { open = it },
                            onUsage = { nav.navigate(Routes.USAGE) },
                            onSettings = { nav.navigate(Routes.SETTINGS) },
                            covered = open != null && hidden,
                        )
                    }
                    open?.let { id ->
                        key(id) {
                            ExpandingOverlay(id, onClosed = { open = null }, modifier = Modifier.hierarchicalFocusGroup(active = true)) { transform ->
                                CloneScreen(
                                    id = id,
                                    onSessions = { waiting -> nav.navigate(Routes.sessions(id, waiting)) },
                                    onChat = { nav.navigate(Routes.chat(id)) },
                                    onScreenshot = { nav.navigate(Routes.shot(id)) },
                                    transform = transform,
                                )
                            }
                        }
                    }
                }
            }
            nested(nav)
        }
    }
}

/** Every destination but the fleet. */
private fun androidx.navigation.NavGraphBuilder.nested(nav: androidx.navigation.NavHostController) {
    composable(Routes.CLONE) { entry ->
        val id = entry.arg("id")
        CloneScreen(
            id = id,
            onSessions = { waiting -> nav.navigate(Routes.sessions(id, waiting)) },
            onChat = { nav.navigate(Routes.chat(id)) },
            onScreenshot = { nav.navigate(Routes.shot(id)) },
        )
    }
    composable(
        Routes.SESSIONS,
        arguments = listOf(navArgument(Routes.WAITING) {
            type = NavType.BoolType
            defaultValue = false
        }),
    ) { entry ->
        val id = entry.arg("id")
        val openWaiting = entry.arguments?.getBoolean(Routes.WAITING) == true
        // A session opens over the list, grown from its card, and closes back into it: the
        // fleet's pattern, with an origin of its own so the two covers never mix.
        val origin = remember { ExpandOrigin() }
        var open by rememberSaveable { mutableStateOf<String?>(null) }
        val hidden by remember { derivedStateOf { origin.cover >= 0.999f } }
        CompositionLocalProvider(LocalExpandOrigin provides origin) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().hierarchicalFocusGroup(active = open == null).coveredBy(origin)) {
                    // The list stops polling while a session is open over it: the session
                    // has its own stream.
                    SessionsScreen(id, onSession = { open = it }, covered = open != null && hidden, paused = open != null, openWaiting = openWaiting)
                }
                open?.let { sid ->
                    key(sid) {
                        ExpandingOverlay(sid, onClosed = { open = null }, modifier = Modifier.hierarchicalFocusGroup(active = true)) { transform ->
                            SessionScreen(id, sid, transform = transform)
                        }
                    }
                }
            }
        }
    }
    composable(Routes.SESSION) { entry -> SessionScreen(entry.arg("id"), entry.arg("sid")) }
    composable(Routes.CHAT) { entry -> HostChatScreen(entry.arg("id")) }
    composable(Routes.SHOT) { entry -> ScreenshotScreen(entry.arg("id")) }
    composable(Routes.USAGE) { UsageScreen() }
    composable(Routes.SETTINGS) { SettingsScreen(onReplies = { nav.navigate(Routes.QUICK) }) }
    composable(Routes.QUICK) { QuickRepliesScreen(onEdit = { nav.navigate(Routes.quickEdit(it)) }) }
    composable(Routes.QUICK_EDIT) { entry ->
        QuickReplyEditScreen(entry.arg("index").toIntOrNull() ?: -1, onDone = { nav.popBackStack() })
    }
}
