package dev.rmng.watch.wear.ui

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.wear.compose.foundation.hierarchicalFocusGroup
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavType
import androidx.navigation.navArgument
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import dev.rmng.watch.wear.core.LinkNotice
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.ui.motion.ExpandOrigin
import dev.rmng.watch.wear.ui.motion.ExpandingOverlay
import dev.rmng.watch.wear.ui.motion.LocalExpandOrigin
import dev.rmng.watch.wear.ui.motion.coveredBy
import kotlinx.coroutines.delay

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
    const val REMOTE = "remote"
    const val SETTINGS = "settings"
    const val QUICK = "quick"
    const val QUICK_EDIT = "quick/{index}"
    const val VOICE_TEST = "voice-test"

    fun clone(id: String) = "clone/${e(id)}"
    fun sessions(id: String, openWaiting: Boolean = false) = "sessions/${e(id)}" + if (openWaiting) "?waiting=true" else ""
    fun chat(id: String) = "chat/${e(id)}"
    fun shot(id: String) = "shot/${e(id)}"
    fun quickEdit(i: Int) = "quick/$i"

    private fun e(s: String): String = Uri.encode(s)
}

/** A path argument. Navigation decodes it. */
private fun NavBackStackEntry.arg(name: String): String = arguments?.getString(name) ?: ""

/**
 * The app's screens. The fleet is the start, and a clone opens over it as an overlay. [links]
 * holds the deep links MainActivity received: each lands on the fleet and opens its clone
 * there ([followLink]), so back always returns to the fleet.
 */
@Composable
fun WearNav(links: LinkInbox = remember { LinkInbox() }) {
    val nav = rememberSwipeDismissableNavController()
    val origin = remember { ExpandOrigin() }
    // The clone open over the fleet. Here, not in the fleet destination, so a link can open one.
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<LinkNotice?>(null) }
    val summary = LocalContext.current.graph.fleet.summary
    // The operator takes over: a link still waiting for the fleet is dropped.
    fun moved() {
        links.drop()
        notice = null
    }
    CompositionLocalProvider(LocalExpandOrigin provides origin) {
        SwipeDismissableNavHost(navController = nav, startDestination = Routes.FLEET) {
            composable(Routes.FLEET) {
                // A clone opens over the fleet, grown from its card, and closes back into it.
                // The fleet holds still only while the clone fully covers it, so it moves again
                // as soon as a back gesture starts to show it.
                val hidden by remember { derivedStateOf { origin.hidden } }
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().hierarchicalFocusGroup(active = open == null).coveredBy(origin)) {
                        FleetScreen(
                            onClone = {
                                moved()
                                open = it
                            },
                            onUsage = {
                                moved()
                                nav.navigate(Routes.USAGE)
                            },
                            onSettings = {
                                moved()
                                nav.navigate(Routes.SETTINGS)
                            },
                            onRemote = {
                                moved()
                                nav.navigate(Routes.REMOTE)
                            },
                            covered = open != null && hidden,
                            notice = notice,
                            front = open == null,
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
                                    onRemote = { nav.navigate(Routes.REMOTE) },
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
    FollowLinks(
        links,
        LinkHost(
            nav = nav,
            origin = origin,
            summary = summary,
            open = { open },
            setOpen = { open = it },
            notify = { notice = it },
            fleetRoute = Routes.FLEET,
            sessionsRoute = { id -> Routes.sessions(id, openWaiting = true) },
        ),
    )
    // A notice about a link stays a moment. The waiting one stays until the wait ends.
    LaunchedEffect(notice) {
        val shown = notice ?: return@LaunchedEffect
        if (shown is LinkNotice.Waiting) return@LaunchedEffect
        delay(LINK_NOTICE_MS)
        if (notice == shown) notice = null
    }
}

/** Every destination but the fleet. */
private fun androidx.navigation.NavGraphBuilder.nested(nav: androidx.navigation.NavHostController) {
    // A clone the remote opened. Its Remote goes back to that remote.
    composable(Routes.CLONE) { entry ->
        val id = entry.arg("id")
        CloneScreen(
            id = id,
            onSessions = { waiting -> nav.navigate(Routes.sessions(id, waiting)) },
            onChat = { nav.navigate(Routes.chat(id)) },
            onScreenshot = { nav.navigate(Routes.shot(id)) },
            onRemote = { if (!nav.popBackStack(Routes.REMOTE, inclusive = false)) nav.navigate(Routes.REMOTE) },
        )
    }
    composable(
        Routes.SESSIONS,
        arguments = listOf(navArgument(Routes.WAITING) {
            type = NavType.BoolType
            defaultValue = false
        }),
    ) { entry ->
        SessionsDestination(entry.arg("id"), openWaiting = entry.arguments?.getBoolean(Routes.WAITING) == true)
    }
    // No list here, so no deck: the session stays the one it opened on.
    composable(Routes.SESSION) { entry -> SessionScreen(entry.arg("id"), entry.arg("sid")) }
    composable(Routes.CHAT) { entry -> HostChatScreen(entry.arg("id")) }
    composable(Routes.SHOT) { entry -> ScreenshotScreen(entry.arg("id")) }
    composable(Routes.USAGE) { UsageScreen() }
    composable(Routes.REMOTE) { RemoteScreen(onClone = { nav.navigate(Routes.clone(it)) }) }
    composable(Routes.SETTINGS) { SettingsScreen(onReplies = { nav.navigate(Routes.QUICK) }, onVoiceTest = { nav.navigate(Routes.VOICE_TEST) }) }
    composable(Routes.VOICE_TEST) { VoiceProbeScreen() }
    composable(Routes.QUICK) { QuickRepliesScreen(onEdit = { nav.navigate(Routes.quickEdit(it)) }) }
    composable(Routes.QUICK_EDIT) { entry ->
        QuickReplyEditScreen(entry.arg("index").toIntOrNull() ?: -1, onDone = { nav.popBackStack() })
    }
}
