package dev.rmng.watch.wear.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.io.LiveUpdates
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.theme.RmngColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/**
 * Asks for the notification permission when a run first starts without it
 * ([LiveUpdates.asking]): the one line reason, then the system prompt on Allow. Not now, a
 * swipe, or a denial in the system prompt leaves notifications off, and the app does not ask
 * again. The system settings can still allow them. A system prompt that closes with no answer,
 * as when a launch of the app clears it, answers nothing: the question shows again.
 *
 * The question waits [delayMs] after the send, so the bubble lands first. It holds while [shown]
 * is false, and while another of the app's dialogs shows ([LocalOpenDialogs]), so two dialogs
 * never stack. It steps aside while the screen is dimmed, and comes back on wake. While [shown],
 * [onAnswered] runs once no question is open: answered here, or on another screen.
 */
@Composable
fun LiveUpdateAsk(shown: Boolean = true, delayMs: Long = 0, onAnswered: () -> Unit = {}) {
    val live = LocalContext.current.graph.liveUpdates
    val asking by live.asking.collectAsStateWithLifecycle()
    val dimmed = LocalAmbient.current.active
    val others = LocalOpenDialogs.current
    val answered by rememberUpdatedState(onAnswered)
    var ready by remember { mutableStateOf(false) }
    var requesting by remember { mutableStateOf(false) }
    LaunchedEffect(asking) {
        ready = false
        if (!asking) return@LaunchedEffect
        delay(delayMs)
        ready = true
    }
    // Not lifecycle bound: a Continue screen in the background closes on an answer in the app.
    if (shown) {
        LaunchedEffect(live) {
            live.asking.first { !it }
            answered()
        }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        requesting = false
        // An empty result: the prompt closed with no answer, and the question shows again.
        if (result.isNotEmpty()) live.answered(result[Manifest.permission.POST_NOTIFICATIONS] == true)
    }
    LiveUpdateAskDialog(
        visible = asking && ready && shown && !requesting && !dimmed && others.count == 0,
        onAllow = {
            requesting = true
            launcher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        },
        onNotNow = { live.answered(false) },
    )
}

/**
 * The app's own dialogs that show now, other than the Live Update question, which waits while
 * [count] is above 0. MainActivity provides one for its window. Count a dialog with
 * [CountOpenDialog].
 */
@Stable
class OpenDialogs {
    var count by mutableIntStateOf(0)
        private set

    internal fun opened() {
        count++
    }

    internal fun closed() {
        count--
    }
}

val LocalOpenDialogs = staticCompositionLocalOf { OpenDialogs() }

/** Counts a dialog in [LocalOpenDialogs] while [open]. */
@Composable
fun CountOpenDialog(open: Boolean) {
    if (!open) return
    val dialogs = LocalOpenDialogs.current
    DisposableEffect(dialogs) {
        dialogs.opened()
        onDispose { dialogs.closed() }
    }
}

/** The question itself: a bell in the working blue, the reason, and Allow (the check) or Not now. */
@Composable
fun LiveUpdateAskDialog(visible: Boolean, onAllow: () -> Unit, onNotNow: () -> Unit) {
    AlertDialog(
        visible = visible,
        onDismissRequest = onNotNow,
        icon = { Icon(Icons.Bell, contentDescription = null, tint = RmngColors.WorkTx) },
        title = { Text("Follow the agent?") },
        text = { Text(LIVE_UPDATE_REASON, textAlign = TextAlign.Center) },
        confirmButton = { AlertDialogDefaults.ConfirmButton(onClick = onAllow) },
        dismissButton = { AlertDialogDefaults.DismissButton(onClick = onNotNow) },
    )
}

/** The one line reason. */
const val LIVE_UPDATE_REASON = "Allow notifications to show its progress while it works on your reply."
