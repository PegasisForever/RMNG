package dev.rmng.watch.wear.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.foundation.LocalReduceMotion
import androidx.wear.compose.material3.ConfirmationDialog
import androidx.wear.compose.material3.ConfirmationDialogDefaults
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.LocalTextStyle
import androidx.wear.compose.material3.OpenOnPhoneDialog
import androidx.wear.compose.material3.OpenOnPhoneDialogDefaults
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.openOnPhoneDialogCurvedText
import dev.rmng.watch.wear.core.Handoff
import dev.rmng.watch.wear.core.PhoneHandoff
import dev.rmng.watch.wear.core.PhoneReach
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.io.PhoneOpener
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.ui.motion.HapticChoreographer
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.PressHaptic
import dev.rmng.watch.wear.ui.motion.ambientFill
import dev.rmng.watch.wear.ui.motion.hiddenInAmbient
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngType
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Open on phone for one screen: [open] sends a clone's page of the web app to the phone
 * ([PhoneHandoff]) and [shown] says which dialog [HandoffDialogs] draws. A phone that took the
 * link plays the confirm haptic, and a failure a heavy click. The button plays the press click.
 */
@Stable
class PhoneHandoffState internal constructor(
    private val scope: CoroutineScope,
    private val opener: PhoneOpener,
    private val serverUrl: suspend () -> String?,
    private val haptics: HapticChoreographer,
) {
    var shown: Handoff by mutableStateOf(Handoff.None)
        private set

    /** The phone's reach as the watch last reported it, while the screen is started. */
    var reach: PhoneReach by mutableStateOf(PhoneReach.UNKNOWN)
        internal set

    private var running = false

    /** The phone has the link and has not answered. */
    private var sending = false

    /**
     * Opens [clone] on the phone. A tap while a launch runs sends nothing more. When the Opening
     * dialog's 4 s ran out before the phone answered, it shows that dialog again.
     */
    fun open(clone: String) {
        if (running) {
            if (sending && shown == Handoff.None) shown = Handoff.Opening
            return
        }
        running = true
        scope.launch {
            try {
                // A store that cannot be read has no URL to give.
                val url = try {
                    serverUrl()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                when (val start = PhoneHandoff.start(url, clone, reach)) {
                    is PhoneHandoff.Start.Refuse -> fail(start.shown)
                    is PhoneHandoff.Start.Open -> send(start.url)
                }
            } finally {
                running = false
            }
        }
    }

    /** [of]'s dialog closed: its time ran out, or a swipe closed it. */
    fun dismiss(of: Handoff) {
        if (shown == of) shown = Handoff.None
    }

    private suspend fun send(url: String) {
        shown = Handoff.Opening
        sending = true
        try {
            withTimeout(PhoneHandoff.OPEN_TIMEOUT_MS) { opener.open(url) }
            if (shown == Handoff.Opening) haptics.play(Haptic.CONFIRM)
        } catch (e: TimeoutCancellationException) {
            fail(PhoneHandoff.failed(reach))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(PhoneHandoff.failed(reach))
        } finally {
            sending = false
        }
    }

    private fun fail(next: Handoff) {
        shown = next
        haptics.play(Haptic.HEAVY)
    }
}

/** Open on phone through the app's [PhoneOpener] and the stored server URL. */
@Composable
fun rememberPhoneHandoff(): PhoneHandoffState {
    val graph = LocalContext.current.graph
    return rememberPhoneHandoff(graph.phone) { graph.serverConfig.load() }
}

/** Open on phone through [opener]. It follows the phone's reach while the screen is started. */
@Composable
fun rememberPhoneHandoff(opener: PhoneOpener, serverUrl: suspend () -> String?): PhoneHandoffState {
    val scope = rememberCoroutineScope()
    val haptics = LocalHaptics.current
    val url by rememberUpdatedState(serverUrl)
    val state = remember(opener, scope, haptics) { PhoneHandoffState(scope, opener, { url() }, haptics) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(state, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { opener.reach.collect { state.reach = it } }
    }
    return state
}

/** The dialogs of [state]. */
@Composable
fun HandoffDialogs(state: PhoneHandoffState) {
    HandoffDialogs(state.shown, state::dismiss)
}

/**
 * Open on phone's dialogs. [Handoff.Opening] plays Material's Open on phone dialog in the
 * operator's green: the ring fills for 4 s, then the icon and its container swap colors. The
 * rest say why nothing opened, in the notice chip's colors: amber for the missing server URL,
 * rose when the phone is not connected or did not open the page. The app's reduced motion
 * reaches Material's dialogs, which then drop the progress ring. A dialog steps aside while the
 * screen is dimmed, and comes back for its full time on wake. The Live Update question waits
 * while one shows ([CountOpenDialog]). Pure: screenshot tests drive it.
 */
@Composable
fun HandoffDialogs(shown: Handoff, onDismiss: (Handoff) -> Unit) {
    CountOpenDialog(shown != Handoff.None)
    val dimmed = LocalAmbient.current.active
    CompositionLocalProvider(LocalReduceMotion provides LocalMotion.current.reduced) {
        val text = OpenOnPhoneDialogDefaults.text
        val style = OpenOnPhoneDialogDefaults.curvedTextStyle
        OpenOnPhoneDialog(
            visible = shown == Handoff.Opening && !dimmed,
            onDismissRequest = { onDismiss(Handoff.Opening) },
            curvedText = { openOnPhoneDialogCurvedText(text, style) },
            colors = OpenOnPhoneDialogDefaults.colors(
                iconColor = RmngColors.MineTx,
                iconContainerColor = RmngColors.MineDeep,
                progressIndicatorColor = RmngColors.Mine,
                progressTrackColor = RmngColors.Track,
                textColor = RmngColors.OnSurface,
            ),
        )

        // The failure stays drawn while its dialog fades out.
        var failure by remember { mutableStateOf<Handoff?>(null) }
        if (shown.failure) failure = shown
        val last = failure
        val tone = if (last == Handoff.NoServer) NoticeTone.WARN else NoticeTone.FAILED
        ConfirmationDialog(
            visible = shown.failure && !dimmed,
            onDismissRequest = { last?.let(onDismiss) },
            text = {
                val (title, hint) = failureText(last)
                // Balanced lines: a wrapped line never leaves one word on its own.
                Text(title, style = LocalTextStyle.current.copy(lineBreak = LineBreak.Heading))
                if (hint != null) Text(hint, style = RmngType.BodyS.copy(lineBreak = LineBreak.Heading), color = RmngColors.OnSurfaceVar, textAlign = TextAlign.Center)
            },
            colors = ConfirmationDialogDefaults.colors(
                iconColor = if (tone == NoticeTone.WARN) RmngColors.WaitTx else RmngColors.AttnHi,
                iconContainerColor = tone.surface,
                textColor = RmngColors.OnSurface,
            ),
        ) {
            val icon = Modifier.size(ConfirmationDialogDefaults.SmallIconSize)
            if (last == Handoff.NoPhone) ConfirmationDialogDefaults.ConnectionFailureIcon(icon) else ConfirmationDialogDefaults.GenericFailureIcon(icon)
        }
    }
}

private val Handoff.failure: Boolean get() = this == Handoff.NoServer || this == Handoff.NoPhone || this == Handoff.NotOpened

/**
 * A failure dialog's title and the line under it, short enough for three lines on the 41 mm
 * screen. The broken phone icon already says what to fix when the phone is not connected.
 */
internal fun failureText(shown: Handoff?): Pair<String, String?> = when (shown) {
    Handoff.NoServer -> "No server URL" to "Set it in Settings."
    Handoff.NoPhone -> "Phone not connected" to null
    else -> "Not opened" to "Check the phone has a browser."
}

/** Open on phone as a round icon button, beside the screenshot's Refresh. It hides in ambient, as Refresh does. */
@Composable
internal fun OpenOnPhoneButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK)
    FilledTonalIconButton(
        onClick = onClick,
        interactionSource = press,
        modifier = modifier.hiddenInAmbient(LocalAmbient.current),
        colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = RmngColors.Surface.copy(alpha = 0.92f), contentColor = RmngColors.OnSurface),
    ) {
        Icon(Icons.Phone, contentDescription = OPEN_ON_PHONE, modifier = Modifier.size(24.dp))
    }
}

/**
 * Open on phone as a small pill in a list, with a touch area 8 dp taller above and below it.
 * The pill is `--surface` with an `--on-surface` label, like the thread's other inline buttons.
 * In ambient it is an outline.
 */
@Composable
internal fun OpenOnPhonePill(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK)
    Box(modifier.clickable(interactionSource = press, indication = null, role = Role.Button, onClick = onClick).padding(vertical = 8.dp)) {
        Row(
            Modifier.ambientFill(RmngColors.Surface, RoundedCornerShape(50)).padding(start = 10.dp, end = 12.dp).height(PILL_HEIGHT),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Phone, contentDescription = null, tint = RmngColors.OnSurface, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(OPEN_ON_PHONE, style = RmngType.LabelS.copy(fontWeight = FontWeight(650)), color = RmngColors.OnSurface, maxLines = 1)
        }
    }
}

const val OPEN_ON_PHONE = "Open on phone"

private val PILL_HEIGHT = 28.dp
