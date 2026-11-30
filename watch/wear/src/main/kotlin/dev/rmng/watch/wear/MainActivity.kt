package dev.rmng.watch.wear

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.foundation.AmbientModeManager
import androidx.wear.compose.foundation.LocalAmbientModeManager
import androidx.wear.compose.foundation.rememberAmbientModeManager
import androidx.wear.compose.material3.AppScaffold
import dev.rmng.watch.wear.data.FleetRepository
import dev.rmng.watch.wear.net.LinkStatus
import dev.rmng.watch.wear.sync.DataLayerSync
import dev.rmng.watch.wear.ui.CrownFeedback
import dev.rmng.watch.wear.ui.LinkInbox
import dev.rmng.watch.wear.ui.LiveUpdateAsk
import dev.rmng.watch.wear.ui.LocalOpenDialogs
import dev.rmng.watch.wear.ui.LocalPinch
import dev.rmng.watch.wear.ui.OpenDialogs
import dev.rmng.watch.wear.ui.PinchGestures
import dev.rmng.watch.wear.ui.RmngTimeText
import dev.rmng.watch.wear.ui.WearNav
import dev.rmng.watch.wear.ui.motion.AmbientHost
import dev.rmng.watch.wear.ui.motion.FLIGHT_MS
import dev.rmng.watch.wear.ui.motion.HapticChoreographer
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.theme.RmngTheme
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * The watch app. While it is started it holds the summary stream (and Wi-Fi, on the Direct
 * path), and drops both when it stops: no call made after that requests Wi-Fi again. It is always
 * on: in ambient mode its screen dims in place ([AmbientHost]).
 *
 * It is `singleTask`, so a deep link ([DeepLink]) reaches it in [onCreate] or [onNewIntent], and
 * [WearNav] follows it.
 */
class MainActivity : ComponentActivity() {
    private val links = LinkInbox()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A restored activity already shows where its link led.
        if (savedInstanceState == null) links.offer(DeepLink.target(intent), cold = true)
        val graph = this.graph
        // The speech engine takes seconds to start, so it starts with the app.
        graph.speaker

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                graph.connection.resume()
                launch {
                    // A new process has pushed nothing yet, and a deferred complication push
                    // dies with the process that scheduled it: draw from the stored summary.
                    val (summary, savedAt) = graph.summaryCache.loadStamped()
                    graph.surfaces.onSummary(summary, savedAt)
                    // The timer that ends a run dies with the process too.
                    graph.liveUpdates.check()
                    DataLayerSync.pull(this@MainActivity)
                }
                try {
                    // A changed transport or URL restarts the stream on the new path.
                    // So does Retry on the unreachable fleet screen.
                    // Open session and chat streams follow a path change too (Connection.routeEpoch).
                    combine(graph.prefs, graph.serverConfig.serverUrl, graph.fleet.retries) { p, url, tries -> listOf(p.mode, p.directUrl, url) to tries }
                        .distinctUntilChanged()
                        .collectLatest { (route, _) ->
                            graph.connection.useRoute(route)
                            graph.fleet.runLive()
                        }
                } finally {
                    graph.connection.pause()
                }
            }
        }

        val haptics = HapticChoreographer(graph.haptics)
        // The double pinch, from Wear OS 7.
        val pinch = PinchGestures.forThisWatch()
        setContent {
            val prefs by graph.prefs.collectAsStateWithLifecycle()
            val view = LocalView.current
            val crownFeedback = remember(view) { CrownFeedback.platform(view) }
            CompositionLocalProvider(LocalAmbientModeManager provides rememberWatchAmbientModeManager()) {
                RmngTheme(haptics, crownTicks = prefs.haptics, crownFeedback = crownFeedback) {
                    AmbientHost {
                        LocalNetworkPermission()
                        // The Live Update question waits while a screen's own dialog shows.
                        CompositionLocalProvider(LocalOpenDialogs provides remember { OpenDialogs() }) {
                            CompositionLocalProvider(LocalPinch provides pinch) {
                                AppScaffold(timeText = { RmngTimeText() }) { WearNav(links) }
                            }
                            // After the bubble lands.
                            LiveUpdateAsk(delayMs = FLIGHT_MS + Motion.SHORT_MS.toLong())
                        }
                        DimmedToFleet(graph.fleet)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        links.offer(DeepLink.target(intent), cold = false)
    }
}

/** Tells the fleet's haptics whether the watch shows the app dimmed ([FleetRepository.dimmed]). */
@Composable
private fun DimmedToFleet(fleet: FleetRepository) {
    val dimmed = LocalAmbient.current.active
    SideEffect { fleet.dimmed = dimmed }
}

/**
 * The platform's ambient manager, which also keeps this activity on screen in ambient mode. Null
 * on a watch without the wear-sdk library it calls: the manifest does not require it.
 */
@Composable
private fun rememberWatchAmbientModeManager(): AmbientModeManager? =
    if (WearSdk.present) rememberAmbientModeManager() else null

private object WearSdk {
    val present: Boolean by lazy {
        try {
            Class.forName("com.google.wear.Sdk")
            true
        } catch (_: ClassNotFoundException) {
            false
        } catch (_: LinkageError) {
            false
        }
    }
}

/**
 * Asks for ACCESS_LOCAL_NETWORK once the app goes direct: from targetSdk 37 a connection to a
 * LAN address times out without it.
 */
@Composable
private fun LocalNetworkPermission() {
    val context = LocalContext.current
    val status by context.graph.connection.status.collectAsStateWithLifecycle()
    var asked by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(status is LinkStatus.Direct) {
        if (status !is LinkStatus.Direct || asked || Build.VERSION.SDK_INT < LOCAL_NETWORK_API) return@LaunchedEffect
        if (context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
            asked = true
            launcher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
    }
}

/** Android 17, where ACCESS_LOCAL_NETWORK first exists. */
private const val LOCAL_NETWORK_API = 37
