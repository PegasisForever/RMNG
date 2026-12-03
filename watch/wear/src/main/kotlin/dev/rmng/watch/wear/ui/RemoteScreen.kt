package dev.rmng.watch.wear.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.core.DeskSwitch
import dev.rmng.watch.wear.core.FleetModel
import dev.rmng.watch.wear.core.Format
import dev.rmng.watch.wear.core.RemoteDial
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.net.reason
import dev.rmng.watch.wear.ui.motion.AmbientColorPainter
import dev.rmng.watch.wear.ui.motion.AnimatedStatusDot
import dev.rmng.watch.wear.ui.motion.BezelRing
import dev.rmng.watch.wear.ui.motion.DotState
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.MorphingLoader
import dev.rmng.watch.wear.ui.motion.PressHaptic
import dev.rmng.watch.wear.ui.motion.ProvideLiveClock
import dev.rmng.watch.wear.ui.motion.RingSegment
import dev.rmng.watch.wear.ui.motion.RingState
import dev.rmng.watch.wear.ui.motion.border
import dev.rmng.watch.wear.ui.motion.collectAsHeldState
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngType
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The desk remote, on the fleet summary. [onClone] opens a clone's screen on the watch. */
@Composable
fun RemoteScreen(onClone: (String) -> Unit) {
    val graph = LocalContext.current.graph
    val summary by graph.fleet.summary.collectAsHeldState()
    RemoteView(summary, activate = { graph.api.activate(it) }, onClone = onClone)
}

/**
 * What the desk remote shows and does, kept in Compose state for the screen. [DeskSwitch] holds
 * the rules: this mirrors its fields after each call, and counts [aims] so the screen can time
 * the crown's rest.
 */
@Stable
internal class RemoteState(desk: String?) {
    private val switch = DeskSwitch(desk, null)

    var target by mutableStateOf<String?>(null)
        private set
    var desk by mutableStateOf(desk)
        private set
    var inFlight by mutableStateOf<String?>(null)
        private set
    var failure by mutableStateOf<String?>(null)
        private set

    /** Bumped by every [aim]: the rest timer starts over. */
    var aims by mutableIntStateOf(0)
        private set

    /** 1 when the last step went toward the end of the list, -1 toward its start. */
    var direction = 1
        private set

    /** Shows [id] with no switch: on open, and when the clone shown left the summary. */
    fun show(id: String) {
        switch.show(id)
        mirror()
    }

    fun aim(id: String, toward: Int) {
        direction = toward
        switch.aim(id)
        aims++
        mirror()
    }

    /** The crown rested: the clone to switch the desk to now, or null. */
    fun rest(): String? {
        switch.rest()
        return switch.due().also { mirror() }
    }

    fun done(id: String, error: String?): DeskSwitch.Outcome = switch.done(id, error).also { mirror() }

    /** The next switch once one ended: the clone the remote moved on to, if it rested there. */
    fun next(): String? = switch.due().also { mirror() }

    fun deskIs(id: String?) {
        switch.deskIs(id)
        mirror()
    }

    private fun mirror() {
        target = switch.target
        desk = switch.desk
        inFlight = switch.inFlight
        failure = switch.failure
    }
}

/**
 * The desk remote: the crown steps through the clones in the fleet's order, one per
 * [RemoteDial.STEP_DP] of turn, with the crown's tick. The bezel ring holds every clone, and the
 * shown clone's arc is lit. In the middle a card in the clone's state colors gives its state and
 * title. When the crown rests [DeskSwitch.REST_MS] on a clone the desk does not show,
 * [activate] selects it on every open desk: the confirm haptic when the desk shows it, a heavy
 * click and the reason when it fails. One switch runs at a time, and the clone the crown last
 * rested on wins. A tap or a double pinch on the card runs [onClone].
 *
 * It opens on the desk's selection, `WatchSummary.selected`, or the first clone. In ambient the
 * card is an outline, the ring a thin line, and the crown moves nothing.
 */
@Composable
fun RemoteView(
    summary: WatchSummary?,
    activate: suspend (String) -> Unit,
    onClone: (String) -> Unit,
) {
    val ambient = LocalAmbient.current
    val haptics = LocalHaptics.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val rows = remember(summary) { summary?.let { FleetModel.rows(it) } ?: emptyList() }
    val attention = remember(summary) { summary?.attention?.toSet() ?: emptySet() }
    val remote = remember { RemoteState(summary?.selected) }
    val dial = remember(density) { RemoteDial(with(density) { RemoteDial.STEP_DP.dp.toPx() }, GESTURE_GAP_MS) }
    val playDetent = rememberDetentPlayer()
    val run by rememberUpdatedState(activate)

    // The clone shown stays the one the operator picked as the list reorders. One that left the
    // summary gives way to the clone now at its place.
    val placed = remember { IntArray(1) }
    val shownIndex = rows.indexOfFirst { it.id == remote.target }.takeIf { it >= 0 }
        ?: if (remote.target == null) rows.indexOfFirst { it.id == summary?.selected }.coerceAtLeast(0) else placed[0].coerceAtMost(rows.lastIndex)
    val row = rows.getOrNull(shownIndex)
    SideEffect {
        if (row != null) {
            placed[0] = shownIndex
            if (remote.target != row.id) remote.show(row.id)
        }
    }
    LaunchedEffect(summary?.selected) { remote.deskIs(summary?.selected) }

    fun send(id: String) {
        scope.launch {
            val error = try {
                run(id)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.reason()
            }
            when (remote.done(id, error)) {
                DeskSwitch.Outcome.SHOWN -> haptics.play(Haptic.CONFIRM)
                DeskSwitch.Outcome.FAILED -> haptics.play(Haptic.HEAVY)
                DeskSwitch.Outcome.STALE -> Unit
            }
            remote.next()?.let(::send)
        }
    }
    LaunchedEffect(remote.aims) {
        if (remote.aims == 0) return@LaunchedEffect
        delay(DeskSwitch.REST_MS)
        remote.rest()?.let(::send)
    }

    fun step(by: Int) {
        val at = rows.indexOfFirst { it.id == remote.target }
        val to = (at + by).coerceIn(0, rows.lastIndex)
        if (at >= 0 && to != at) remote.aim(rows[to].id, if (to > at) 1 else -1)
    }

    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val segments = remember(rows, attention) {
        rows.map { RingSegment(it.id, RingState.of(DotState.of(FleetModel.dot(it, it.id in attention))), alert = it.id in attention) }
    }

    ProvideLiveClock {
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .onRotaryScrollEvent {
                    // The dimmed screen shows no change until the wrist rises: the crown waits too.
                    if (ambient.active || rows.isEmpty()) return@onRotaryScrollEvent true
                    val at = rows.indexOfFirst { r -> r.id == remote.target }.takeIf { i -> i >= 0 } ?: return@onRotaryScrollEvent true
                    val turn = dial.onCrown(at, rows.size, it.verticalScrollPixels, it.uptimeMillis)
                    if (turn.index != at) remote.aim(rows[turn.index].id, if (turn.index > at) 1 else -1)
                    turn.detent?.let { d -> playDetent(d, it.inputDeviceId) }
                    true
                }
                .focusRequester(focus)
                .focusable()
                .semantics {
                    customActions = listOf(
                        CustomAccessibilityAction("Next clone") {
                            step(1)
                            true
                        },
                        CustomAccessibilityAction("Previous clone") {
                            step(-1)
                            true
                        },
                    )
                },
        ) {
            val side = maxWidth * CARD_SIDE
            // Wear Material 3's small screen: the title takes two lines and the ticket goes.
            val compact = maxWidth < SMALL_SCREEN
            ScreenScaffold(timeText = { RmngTimeText(top = TIME_TOP) }) { _ ->
                when {
                    summary == null -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                        MorphingLoader(size = 44.dp)
                        Spacer(Modifier.height(8.dp))
                        Text("Loading the fleet", style = RmngType.LabelS, color = RmngColors.OnSurfaceVar)
                    }
                    row == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("No clones running", style = RmngType.LabelS, color = RmngColors.OnSurfaceVar)
                    }
                    // Between the time and the ring's bottom arcs.
                    else -> Column(
                        Modifier.fillMaxSize().padding(start = side, end = side, top = CONTENT_TOP, bottom = CONTENT_BOTTOM),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        RemoteCard(row, row.id in attention, remote.direction, compact, onOpen = { onClone(row.id) })
                        Spacer(Modifier.height(8.dp))
                        DeskLine(remote, rows)
                    }
                }
            }
            BezelRing(
                segments = segments,
                highlightKey = remote.target,
                inset = RING_INSET,
                track = RING_TRACK,
                // The repository plays the attention buzz: this ring does not claim it.
                silent = true,
            )
        }
    }
}

/**
 * The shown clone as a fleet card at the middle of the screen: its dot and state, its title over
 * up to three lines and its ticket, or two lines and no ticket when [compact]. A new clone rolls
 * in from the way the crown turned, and the one it replaces rolls out the other way, both
 * clipped to the card.
 */
@Composable
private fun RemoteCard(row: CloneRow, attention: Boolean, direction: Int, compact: Boolean, onOpen: () -> Unit) {
    val motion = LocalMotion.current
    val ambient = LocalAmbient.current
    val dot = DotState.of(FleetModel.dot(row, attention))
    val look = RowLook.of(dot)
    val surface by animateColorAsState(look.surface, motion.timed(Motion.SHORT_MS), label = "remote card")
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK)
    val spot = rememberPinchSpot("remote.clone")
    PinchHaptics {
        Button(
            onClick = onOpen,
            containerPainter = remember(surface, ambient) { AmbientColorPainter(surface, ambient) },
            border = ambient.border(look.surface),
            shape = RoundedCornerShape(CARD_CORNER),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = if (compact) 10.dp else 12.dp),
            interactionSource = press,
            modifier = Modifier.fillMaxWidth().pinch(spot, "open ${row.displayTitle}", press, onOpen),
        ) {
            AnimatedContent(
                targetState = row to attention,
                // The same clone in a new state stays in place: its dot and colors change.
                contentKey = { it.first.id },
                transitionSpec = {
                    val dy = if (motion.reduced) 0 else direction
                    (fadeIn(motion.enter(Motion.SHORT_MS)) + slideInVertically(motion.snappy()) { it * dy }) togetherWith
                        (fadeOut(motion.exit(Motion.MICRO_MS)) + slideOutVertically(motion.snappy()) { -it * dy })
                },
                contentAlignment = Alignment.Center,
                label = "remote clone",
                modifier = Modifier.fillMaxWidth(),
            ) { (shown, needs) ->
                val shownDot = DotState.of(FleetModel.dot(shown, needs))
                val shownLook = RowLook.of(shownDot)
                val content: @Composable () -> Unit = {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            AnimatedStatusDot(shownDot, size = 12.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(Format.stateLabel(shown, needs), style = RmngType.LabelM, color = shownLook.subtitle, maxLines = 1)
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            shown.displayTitle,
                            style = RmngType.TitleL,
                            color = shownLook.title,
                            textAlign = TextAlign.Center,
                            maxLines = if (compact) 2 else 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        shown.ticket?.takeIf { it.isNotBlank() && !compact }?.let {
                            Spacer(Modifier.height(2.dp))
                            Text(it, style = RmngType.LabelS, color = shownLook.subtitle, maxLines = 1)
                        }
                    }
                }
                PinchHint(spot, Modifier.fillMaxWidth(), tint = shownLook.title) { content() }
            }
        }
    }
}

/**
 * What the desk shows: "On desk" in the operator's green when it is the clone on screen, then
 * "Showing on desk" while the switch runs, the reason a switch failed, or the clone the desk
 * shows now ("Nothing on desk" when it shows none).
 */
@Composable
private fun DeskLine(remote: RemoteState, rows: List<CloneRow>) {
    val motion = LocalMotion.current
    val line = when {
        remote.target != null && remote.target == remote.desk -> DeskText("On desk", RmngColors.MineTx, check = true)
        remote.inFlight != null && remote.inFlight == remote.target -> DeskText("Showing on desk", RmngColors.OnSurfaceVar)
        remote.failure != null -> DeskText("Not shown: ${remote.failure}", RmngColors.AttnHi)
        remote.desk == null -> DeskText("Nothing on desk", RmngColors.OnSurfaceVar)
        else -> DeskText("Desk: " + (rows.firstOrNull { it.id == remote.desk }?.displayTitle ?: remote.desk), RmngColors.OnSurfaceVar)
    }
    AnimatedContent(
        targetState = line,
        // The new line fades in once the old one is gone, so the two never overlap.
        transitionSpec = { fadeIn(motion.enter(Motion.SHORT_MS, delayMs = Motion.MICRO_MS)) togetherWith fadeOut(motion.exit(Motion.MICRO_MS)) },
        contentAlignment = Alignment.TopCenter,
        label = "desk line",
    ) { l ->
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center, modifier = Modifier.fillMaxWidth()) {
            if (l.check) {
                Icon(Icons.Desktop, contentDescription = null, tint = l.color, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
            }
            Text(l.text, style = RmngType.LabelS, color = l.color, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

private data class DeskText(val text: String, val color: androidx.compose.ui.graphics.Color, val check: Boolean = false)

/** The fleet ring's place: its outer edge 10 dp in, over an 8 dp track. */
private val RING_INSET = 10.dp
private val RING_TRACK = 8.dp

/** The time inside the ring, as on the fleet. */
private val TIME_TOP = 22.dp

/** The card's side margin, a share of the screen width: 30 dp of 228, inside the ring's arcs. */
private const val CARD_SIDE = 30f / 228f

/** The content's room: under the time, and over the ring's bottom arcs. */
private val CONTENT_TOP = 42.dp
private val CONTENT_BOTTOM = 26.dp

/** Wear Material 3's small screen: narrower than 225 dp. */
private val SMALL_SCREEN = 225.dp
private val CARD_CORNER = 26.dp
