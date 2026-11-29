package dev.rmng.watch.wear

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.material3.AppScaffold
import dev.rmng.watch.wear.net.LinkStatus
import dev.rmng.watch.wear.sync.DataLayerSync
import dev.rmng.watch.wear.ui.RmngTimeText
import dev.rmng.watch.wear.ui.WearNav
import dev.rmng.watch.wear.ui.motion.HapticChoreographer
import dev.rmng.watch.wear.ui.theme.RmngTheme
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * The watch app. While it is started it holds the summary stream (and Wi-Fi, on the Direct
 * path), and drops both when it stops: no call made after that requests Wi-Fi again.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val graph = this.graph
        // The speech engine takes seconds to start, so it starts with the app.
        graph.speaker

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                graph.connection.resume()
                launch {
                    // A new process has pushed nothing yet, and a deferred complication push
                    // dies with the process that scheduled it: draw from the stored summary.
                    graph.surfaces.onSummary(graph.summaryCache.load())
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
        setContent {
            RmngTheme(haptics) {
                LocalNetworkPermission()
                AppScaffold(timeText = { RmngTimeText() }) { WearNav() }
            }
        }
    }
}

/**
 * Asks for ACCESS_LOCAL_NETWORK once the app goes direct: from targetSdk 37 a connection to a
 * LAN address times out without it.
 */
@androidx.compose.runtime.Composable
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
