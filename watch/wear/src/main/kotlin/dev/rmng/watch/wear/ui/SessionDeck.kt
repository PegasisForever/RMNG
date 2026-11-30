package dev.rmng.watch.wear.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.RotaryScrollEvent
import androidx.compose.ui.input.rotary.onPreRotaryScrollEvent
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.wear.compose.foundation.hierarchicalFocusGroup
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Text
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.wear.core.CrownPull
import dev.rmng.watch.wear.core.FleetModel
import dev.rmng.watch.wear.core.Neighbors
import dev.rmng.watch.wear.core.SessionFlow
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.ui.motion.collectAsHeldState
import dev.rmng.watch.wear.ui.motion.ContainerTransformScope
import dev.rmng.watch.wear.ui.motion.DotState
import dev.rmng.watch.wear.ui.motion.ExpandOrigin
import dev.rmng.watch.wear.ui.motion.ExpandSource
import dev.rmng.watch.wear.ui.motion.ExpandingOverlay
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.ui.motion.HapticChoreographer
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.LocalExpandOrigin
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.MotionSpec
import dev.rmng.watch.wear.ui.motion.coveredBy
import dev.rmng.watch.wear.ui.motion.growFrom
import dev.rmng.watch.wear.ui.motion.sinksUnder
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngType
import kotlin.math.abs
import kotlin.math.sign
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/**
 * The sessions of one clone (WearNav's sessions destination): the list, and over it the session
 * opened from a card, grown from the card and closed back into it. The open session moves to
 * its neighbors in the list without closing ([SessionDeck]).
 */
@Composable
fun SessionsDestination(id: String, openWaiting: Boolean) {
    val graph = LocalContext.current.graph
    val vm = viewModel(key = "sessions:$id") { SessionsViewModel { graph.api.sessions(id) } }
    val ui by vm.state.collectAsHeldState()
    // Dimmed, the list shows news only on a tick: it loads once per tick instead of polling.
    val ambient = LocalAmbient.current
    LaunchedEffect(vm, ambient) { snapshotFlow { if (ambient.active) ambient.ticks else null }.collect(vm::dimmed) }
    SessionsDestination(
        ui = ui,
        title = graph.fleet.summary.value?.clone(id)?.displayTitle ?: id,
        openWaiting = openWaiting,
        // The list stops polling while a session is open over it: the session has its own stream.
        onPause = vm::pause,
        onSwitch = { graph.speaker.stop() },
        prefetch = { s ->
            val ahead = sessionViewModel(id, s.id, s)
            LaunchedEffect(ahead) { ahead.prefetch() }
        },
    ) { slot -> SessionScreen(id, slot.sid, slot.transform, slot.seed, slot.active, slot.deck) }
}

/**
 * [SessionsDestination] with its list given, so tests drive it with no network. [onPause]
 * hears whether a session is open over the list. [onSwitch] runs as the deck moves to another
 * session. [prefetch] loads a neighbor's transcript ahead of a switch to it. [session] draws one
 * session of the deck.
 */
@Composable
fun SessionsDestination(
    ui: SessionsUi,
    title: String,
    openWaiting: Boolean = false,
    onPause: (Boolean) -> Unit = {},
    onSwitch: () -> Unit = {},
    listState: TransformingLazyColumnState = rememberTransformingLazyColumnState(),
    prefetch: @Composable (AgentSession) -> Unit = {},
    session: @Composable (SessionSlot) -> Unit,
) {
    // The fleet's pattern, with an origin of its own so the two covers never mix.
    val origin = remember { ExpandOrigin() }
    // The tapped card's session: the overlay's key, so a switch never replays the open.
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    // The session on screen, and whether the deck moved since the tap.
    var shown by rememberSaveable { mutableStateOf<String?>(null) }
    var flowed by rememberSaveable { mutableStateOf(false) }
    val hidden by remember { derivedStateOf { origin.hidden } }

    val paused = open != null
    val pause by rememberUpdatedState(onPause)
    LaunchedEffect(paused) { pause(paused) }

    val order = remember(ui.sessions) { SessionFlow.order(ui.sessions) }
    val latestOrder by rememberUpdatedState(order)
    val latestUi by rememberUpdatedState(ui)
    val switched by rememberUpdatedState(onSwitch)
    val haptics by rememberUpdatedState(LocalHaptics.current)
    val motion by rememberUpdatedState(LocalMotion.current)
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val deck = remember(listState) {
        SessionDeck(
            order = { latestOrder },
            shownNow = { shown ?: open },
            show = { to ->
                switched()
                // The list centers the session's card under the opaque overlay, so back returns
                // to it. Not requestScrollToItem: the list reads that request only when something
                // else measures it, and nothing does while the session covers it.
                SessionFlow.sessionItemIndex(latestUi.sessions, latestUi.error, to.id)?.let { i -> scope.launch { listState.scrollToItem(i) } }
                shown = to.id
                flowed = true
            },
            pull = CrownPull(with(density) { CrownPull.COMMIT_DP.dp.toPx() }),
            haptics = { haptics },
            motion = { motion },
        )
    }

    CompositionLocalProvider(LocalExpandOrigin provides origin) {
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().hierarchicalFocusGroup(active = open == null).coveredBy(origin)) {
                SessionsScreen(
                    ui,
                    title,
                    onSession = { sid ->
                        open = sid
                        shown = sid
                        flowed = false
                    },
                    covered = open != null && hidden,
                    openWaiting = openWaiting,
                    state = listState,
                    front = open == null,
                )
            }
            open?.let { tapped ->
                key(tapped) {
                    ExpandingOverlay(
                        tapped,
                        onClosed = {
                            open = null
                            shown = null
                            flowed = false
                            deck.closed()
                        },
                        modifier = Modifier.hierarchicalFocusGroup(active = true),
                        // After a switch the list centered the shown session's card: back closes into it.
                        closeTo = { shown ?: tapped },
                        rebuildOnBack = { flowed },
                        onBackStarted = deck::backStarted,
                    ) { transform ->
                        SessionSlots(deck, shown ?: tapped, transform, session)
                    }
                }
            }
            deck.warming?.let { s -> key(s.id) { prefetch(s) } }
        }
    }
}

/**
 * The shown session of [deck], and while it switches, the session it leaves under it. A switch
 * the crown pulled grows the shown session out of the peek card while the one left sinks
 * ([SessionDeck.Grow]). A switch from an accessibility action, or with reduced motion,
 * crossfades the two over [Motion.MICRO_MS]. The deck root holds the crown while a switch runs
 * and for the rest of the gesture that made it, so one long spin moves one session.
 */
@Composable
private fun SessionSlots(deck: SessionDeck, shown: String, transform: ContainerTransformScope, session: @Composable (SessionSlot) -> Unit) {
    val motion = LocalMotion.current
    // Not keyed on the motion: dimming must not drop a spring-back in flight.
    LaunchedEffect(deck) { deck.springsBack() }
    val leaving = deck.leaving
    val grow = deck.growing
    LaunchedEffect(deck, leaving) { if (leaving != null) deck.settle(motion) }
    val sink = with(LocalDensity.current) { SINK_TRAVEL.toPx() }
    Box(Modifier.fillMaxSize().onPreRotaryScrollEvent { deck.hold(it) }) {
        // The session left behind draws under the one shown.
        for (sid in listOfNotNull(leaving?.takeIf { it != shown }, shown)) {
            key(sid) {
                val isShown = sid == shown
                val look = when {
                    grow == null -> Modifier.graphicsLayer { alpha = if (isShown) deck.fade else 1f - deck.fade }
                    isShown -> Modifier.growFrom(grow.launch, { grow.progress.value })
                    // It goes on the way the crown pushed it.
                    else -> Modifier.sinksUnder({ grow.progress.value }, if (grow.toNext) -sink else sink)
                }
                // Each session is a focus group of its own, active while it shows, so the crown
                // turns the shown session's list. The shown one takes touches outside the grow's
                // clip too, so none reaches the session it left.
                Box(
                    Modifier
                        .fillMaxSize()
                        .hierarchicalFocusGroup(active = isShown)
                        .then(if (isShown) Modifier.takesTouches() else Modifier.clearAndSetSemantics {})
                        .then(look),
                ) {
                    val shownTransform = if (isShown) grow?.scope ?: transform else null
                    session(SessionSlot(sid, deck.seed(sid), active = isShown, shownTransform, deck))
                }
            }
        }
    }
}

/** How far the session a switch leaves moves on as it sinks. */
private val SINK_TRAVEL = 24.dp

/** Takes every touch on its bounds from what lies under it, and passes them on to its content. */
private fun Modifier.takesTouches(): Modifier = pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }

/** One session of a [SessionDeck], as its screen gets it. */
data class SessionSlot(
    val sid: String,
    /** The list's card of the session: its title and state show before the stream answers. */
    val seed: AgentSession?,
    /** True while the session shows: only it streams and takes the crown. */
    val active: Boolean,
    val transform: ContainerTransformScope?,
    val deck: SessionDeck,
)

/**
 * The open session's place among its clone's sessions, in the order the list showed them (the
 * list holds still while a session is open over it): its neighbors, and the switch to them.
 * The deck keeps no history: back closes to the list from whichever session shows.
 *
 * The crown switches too. Its turn past an end of the shown transcript is the [pull]: a card of
 * the session that way peeks in ([FlowPeeks]) and the transcript lifts away from that end. A
 * pull that fills its ring switches with a click, and the session grows out of that card
 * ([Grow]). [CrownPull] has the rules.
 */
@Stable
class SessionDeck internal constructor(
    private val order: () -> List<AgentSession>?,
    private val shownNow: () -> String?,
    private val show: (AgentSession) -> Unit,
    private val pull: CrownPull,
    private val haptics: () -> HapticChoreographer,
    private val motion: () -> MotionSpec,
) {
    /** The neighbor whose transcript loads ahead of a switch to it ([warm]). */
    var warming by mutableStateOf<AgentSession?>(null)
        internal set

    /** The session the last switch left, while it fades out. */
    var leaving by mutableStateOf<String?>(null)
        private set

    /** The crossfade of a switch with no [growing]: 0 shows the session left, 1 the one shown. */
    internal var fade by mutableFloatStateOf(1f)
        private set

    /** The shown session growing out of the peek it was pulled from, while it does. */
    internal var growing by mutableStateOf<Grow?>(null)
        private set

    /**
     * A switch the crown pulled: the shown session grows out of the peek card's [launch] on
     * [Motion.FLOW_DAMPING] and [Motion.FLOW_STIFFNESS], from [velocity] (progress per second),
     * and the session left sinks under it, onward the way the crown pushed it ([toNext]). [scope]
     * flies the peek's agent, status and title into the shown session's own.
     */
    @Stable
    internal class Grow(val launch: ExpandOrigin.Launch, val toNext: Boolean, val velocity: Float) {
        val progress = Animatable(0f)
        val scope = ContainerTransformScope(launch, progress)
    }

    /** The pull on screen, signed like [CrownPull.progress]. It springs back after a pull lets go. */
    private var shownPull by mutableFloatStateOf(0f)

    /** The pull the session left had on screen when the switch began. */
    private var leavingPull by mutableFloatStateOf(0f)

    /** Asks for the pull to spring back after the delay sent, in ms. */
    private val springs = Channel<Long>(Channel.CONFLATED)

    /** The sessions before and after [sid]. The list never wraps around. */
    fun neighbors(sid: String): Neighbors = SessionFlow.neighbors(order(), sid)

    /** The list's card of [sid]. */
    fun seed(sid: String): AgentSession? = order()?.firstOrNull { it.id == sid }

    /**
     * Shows the session after [sid], or the one before it. Only the shown session moves the
     * deck. False when there is no session that way.
     */
    fun flow(sid: String, toNext: Boolean): Boolean = flow(sid, toNext, pulled = 0f)

    /**
     * Switches from [sid] to its neighbor that way. A switch the crown [pulled] (signed like
     * [CrownPull.progress]) keeps the pull the session left shows, and grows the neighbor out of
     * [launch], the peek's card, when there is one.
     */
    private fun flow(sid: String, toNext: Boolean, pulled: Float, launch: ExpandOrigin.Launch? = null, velocity: Float = 0f): Boolean {
        val to = neighborOf(sid, toNext) ?: return false
        warming = null
        leaving = sid
        // The transcript left holds the lift it had, under a peek that stays where it was.
        leavingPull = if (pulled != 0f && shownPull * pulled > 0f) shownPull else pulled
        growing = launch?.let { Grow(it, toNext, velocity) }
        fade = if (growing != null) 1f else 0f
        shownPull = 0f
        pull.drop()
        show(to)
        return true
    }

    /** Loads the transcript of the shown [sid]'s neighbor that way, if it has one. */
    fun warm(sid: String, toNext: Boolean) {
        neighborOf(sid, toNext)?.let { warming = it }
    }

    /** The pull [sid] shows, signed like [CrownPull.progress]: 0 for a session that is not on screen. */
    internal fun pullOf(sid: String): Float = when (sid) {
        leaving -> leavingPull
        shownNow() -> shownPull
        else -> 0f
    }

    /** The first line of the card that peeks in for [s] (see [SessionFlow.peekLabel]). */
    internal fun peekLabel(s: AgentSession, toNext: Boolean, now: Long, short: Boolean): String =
        SessionFlow.peekLabel(order(), s, toNext, now, short)

    /** Shows a pull of [progress] toward the session that way, held still: for screenshots. */
    internal fun showPull(toNext: Boolean, progress: Float) {
        shownPull = if (toNext) progress else -progress
    }

    private fun neighborOf(sid: String, toNext: Boolean): AgentSession? {
        if (sid != shownNow()) return null
        val n = neighbors(sid)
        return if (toNext) n.next else n.previous
    }

    /** The deck root's crown: it takes the events of a switch and of the gesture that made it. */
    internal fun hold(e: RotaryScrollEvent): Boolean {
        if (leaving == null && !pull.holds(e.uptimeMillis)) return false
        pull.held(e.uptimeMillis)
        return true
    }

    /** A crown event on [slot]'s transcript. The first of a gesture can arm a switch, which loads that neighbor. */
    internal fun onCrown(slot: PullSlot, e: RotaryScrollEvent) {
        if (slot.sid != shownNow()) return
        val armed = pull.onCrown(e.uptimeMillis, e.verticalScrollPixels, slot.ends())
        if (armed != null) warm(slot.sid, armed == CrownPull.Side.NEXT)
    }

    /** A finger on [slot]'s transcript: touch keeps the list's own stretch. */
    internal fun onTouch(slot: PullSlot) {
        if (slot.sid != shownNow()) return
        pull.onTouch()
        springBack(now = true)
    }

    /** Something on [slot]'s screen rules a switch out, or a record moved the end of its transcript. */
    internal fun drop(slot: PullSlot) {
        if (slot.sid != shownNow()) return
        pull.drop()
        springBack(now = true)
    }

    /** [delta] px of the list's scroll, positive toward the end, before the list takes it. Returns the px the pull took. */
    internal fun onPreScroll(slot: PullSlot, delta: Float): Float {
        if (slot.sid != shownNow()) return 0f
        val taken = pull.onPreScroll(delta)
        if (taken != 0f) {
            shownPull = pull.progress
            springBack(now = pull.pull == 0f)
        }
        return taken
    }

    /** [leftover] px the list could not scroll, positive past the end. Returns the px the pull took. */
    internal fun onPostScroll(slot: PullSlot, leftover: Float): Float {
        if (leftover == 0f) return 0f
        // The list a switch left still glides on the turn that made it: no stretch as it fades.
        if (slot.sid != shownNow()) return if (slot.sid == leaving) leftover else 0f
        // A pull springing back goes on from where it shows.
        if (pull.pull == 0f && shownPull != 0f && sign(shownPull) == sign(leftover)) pull.carry(shownPull)
        val taken = pull.onPostScroll(leftover, slot.ends())
        val commit = taken.commit
        when {
            commit != null -> {
                // In the frame the switch starts.
                haptics().play(Haptic.CLICK)
                val toNext = commit == CrownPull.Side.NEXT
                val launch = if (motion().reduced) null else neighborOf(slot.sid, toNext)?.let { slot.launch(it) }
                // A brisk turn opens the session faster.
                val velocity = (taken.velocity / pull.commitPx).coerceIn(0f, MAX_GROW_VELOCITY)
                flow(slot.sid, toNext, pulled = if (toNext) 1f else -1f, launch, velocity)
            }
            pull.spent -> Unit
            taken.px != 0f -> {
                shownPull = pull.progress
                springBack(now = false)
            }
            pull.pull == 0f -> springBack(now = true)
        }
        return taken.px
    }

    private fun springBack(now: Boolean) {
        if (now && shownPull == 0f) return
        springs.trySend(if (now) 0L else CrownPull.RELEASE_MS)
    }

    /**
     * Springs the pull back to rest once the crown lets go: [CrownPull.RELEASE_MS] after the
     * last leftover, or at once when the pull drops. It reads the motion as each spring starts,
     * so it snaps in ambient. Run it for as long as the deck shows.
     */
    internal suspend fun springsBack() {
        springs.receiveAsFlow().collectLatest { wait ->
            if (wait > 0L) {
                delay(wait)
                pull.release()
            }
            if (shownPull != 0f) animate(shownPull, 0f, animationSpec = motion().snappy()) { v, _ -> shownPull = v }
            shownPull = 0f
        }
    }

    /**
     * Runs the switch to its end: the grow on [MotionSpec.flow], or else a straight
     * [Motion.MICRO_MS] crossfade. Then the session left goes.
     */
    internal suspend fun settle(motion: MotionSpec) {
        val g = growing
        if (g != null) {
            g.progress.animateTo(1f, motion.flow(), initialVelocity = g.velocity)
        } else {
            animate(fade, 1f, animationSpec = tween(Motion.MICRO_MS, easing = LinearEasing)) { v, _ -> fade = v }
        }
        rest()
    }

    /** A back gesture started: a switch in flight ends at once, so the session shown is the one that closes. */
    internal fun backStarted() = rest()

    /** The overlay closed: the deck rests until the next tap. */
    internal fun closed() {
        warming = null
        rest()
        shownPull = 0f
        pull.drop()
    }

    private fun rest() {
        growing = null
        fade = 1f
        leaving = null
        leavingPull = 0f
    }
}

/**
 * The crown's pull on one session's transcript in a [SessionDeck]. Put [modifier] in the
 * transcript's modifier, after crownInput and before ThreadFollow's nested scroll, so the pull
 * drains a turn back before the follow sees it and takes only what the list left.
 * [blocked] is true while the screen rules a switch out.
 */
@Stable
internal class PullSlot(
    val deck: SessionDeck,
    val sid: String,
    val state: TransformingLazyColumnState,
    /** The peek card's corner radius, in px. */
    private val peekCorner: Float,
    private val blocked: () -> Boolean,
) {
    /** The bounds of the card that peeks in, and of its parts. */
    val source = ExpandSource()

    /** A launch from the peek of [to] where it stands now, or null when it is not on screen. */
    fun launch(to: AgentSession): ExpandOrigin.Launch? = source.toLaunch(to.id, CardLook.of(to).surface, peekCorner)

    /**
     * The band of the thread the peek takes as last placed, in px: from the bottom edge to its
     * top for the next session, from the top edge to its bottom as a negative for the previous.
     */
    private var band by mutableFloatStateOf(0f)

    val blockedNow: Boolean get() = blocked()

    /** The band the peek takes while it shows, for threadFade's cut, else 0. */
    fun cut(): Float = if (deck.pullOf(sid) == 0f) 0f else band

    /**
     * Places the peek [bottom] over the bottom edge for the next session, or [top] under the top
     * edge for the previous one, and records its band. The next session's peek never rises over
     * [top]: on a small screen it covers the controls' tops rather than the status line.
     */
    fun Modifier.peekPlace(toNext: Boolean, top: Dp, bottom: Dp): Modifier = layout { measurable, constraints ->
        val peek = measurable.measure(constraints.copy(minHeight = 0))
        val h = constraints.maxHeight
        val topPx = top.roundToPx()
        val y = if (toNext) maxOf(topPx, h - bottom.roundToPx() - peek.height) else topPx
        layout(constraints.maxWidth, h) {
            band = if (toNext) (h - y).toFloat() else -(y + peek.height).toFloat()
            peek.place(0, y)
        }
    }

    /** How far the rows in the peek's band have faded out: twice as fast as the peek fades in, so text never shows through text. */
    fun bandCleared(): Float = peekShown(2f * abs(deck.pullOf(sid)))

    fun ends(): CrownPull.Ends {
        val n = deck.neighbors(sid)
        return CrownPull.Ends(
            atEnd = !state.canScrollForward,
            atTop = !state.canScrollBackward,
            hasNext = n.next != null,
            hasPrevious = n.previous != null,
            blocked = blocked(),
        )
    }

    // Nested scroll offsets point the other way: a scroll toward the end is negative.
    private val connection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (source != NestedScrollSource.UserInput) return Offset.Zero
            return Offset(0f, -deck.onPreScroll(this@PullSlot, -available.y))
        }

        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            if (source != NestedScrollSource.UserInput) return Offset.Zero
            return Offset(0f, -deck.onPostScroll(this@PullSlot, -available.y))
        }
    }

    val modifier: Modifier = Modifier
        .onPreRotaryScrollEvent {
            deck.onCrown(this, it)
            false
        }
        .pointerInput(this) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.any { it.pressed && !it.previousPressed }) deck.onTouch(this@PullSlot)
                }
            }
        }
        .nestedScroll(connection)
}

/**
 * The card of the session the crown pulls toward, over the transcript's end ([bottom], from
 * the screen's bottom) or under the status line ([top]), [side] in from the edges. It rises in
 * with the pull and its ring fills: a full ring switches. It reads the pull only while drawing,
 * so a pull never recomposes the screen. Put it in a box that fills the screen.
 */
@Composable
internal fun FlowPeeks(slot: PullSlot, neighbors: Neighbors, now: Long, top: Dp, bottom: Dp, side: Dp) {
    val deck = slot.deck
    val way by remember(slot) { derivedStateOf { sign(deck.pullOf(slot.sid)) } }
    val toNext = way > 0f
    val s = when {
        way > 0f -> neighbors.next
        way < 0f -> neighbors.previous
        else -> null
    } ?: return
    key(toNext) {
        // A line too long for the card drops its details.
        var short by remember(s.id) { mutableStateOf(false) }
        FlowPeek(
            s = s,
            toNext = toNext,
            label = deck.peekLabel(s, toNext, now, short),
            onOverflow = { short = true },
            progress = { abs(deck.pullOf(slot.sid)) },
            source = slot.source,
            modifier = with(slot) { Modifier.peekPlace(toNext, top, bottom) }.padding(horizontal = side),
        )
    }
}

/**
 * The neighbor [s] as a compact sessions card: its dot ringed by the pull's [progress], its
 * agent, "Next · Busy · 4 min", and its title. It fades in over the first half of the pull, and
 * with full motion it also grows from 92% and rises 16 dp from beyond its edge.
 */
@Composable
private fun FlowPeek(
    s: AgentSession,
    toNext: Boolean,
    label: String,
    onOverflow: () -> Unit,
    progress: () -> Float,
    source: ExpandSource,
    modifier: Modifier,
) {
    val motion = LocalMotion.current
    val look = CardLook.of(s)
    val ring = when (s.status) {
        SessionStatus.BUSY -> RmngColors.Work
        SessionStatus.WAITING -> RmngColors.Wait
        else -> RmngColors.OnSurfaceVar
    }
    val dot = DotState.of(FleetModel.sessionDot(s)).color
    Box(
        modifier
            .fillMaxWidth()
            .graphicsLayer {
                val p = progress().coerceIn(0f, 1f)
                alpha = peekShown(p)
                if (!motion.reduced) {
                    val k = lerp(PEEK_FROM_SCALE, 1f, p)
                    scaleX = k
                    scaleY = k
                    translationY = (if (toNext) 1f else -1f) * PEEK_TRAVEL.toPx() * (1f - p)
                }
                transformOrigin = TransformOrigin(0.5f, if (toNext) 1f else 0f)
            }
            .then(with(source) { Modifier.container() })
            .clip(RoundedCornerShape(PEEK_CORNER))
            .background(look.surface)
            // A hint for the crown: TalkBack moves with the "Next session" and "Previous session" actions.
            .clearAndSetSemantics {}
            .padding(PaddingValues(start = 12.dp, end = 16.dp, top = 5.dp, bottom = 5.dp)),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PullRing(progress, ring, dot)
                AgentMark(s.agent, with(source) { Modifier.part("agent") }, size = 14.dp)
                Text(
                    label,
                    style = RmngType.LabelS,
                    color = look.eyebrow,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { if (it.hasVisualOverflow) onOverflow() },
                    modifier = with(source) { Modifier.part("status") },
                )
            }
            Text(
                s.displayTitle,
                style = RmngType.TitleM,
                color = look.title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = with(source) { Modifier.padding(top = 1.dp).part("title") },
            )
        }
    }
}

/** The neighbor's dot in a 2 dp ring that fills clockwise from the top with [progress]. */
@Composable
private fun PullRing(progress: () -> Float, ring: Color, dot: Color) {
    Box(
        Modifier.size(RING_SIZE).drawBehind {
            val w = RING_STROKE.toPx()
            val r = size.minDimension / 2f - w / 2f
            val c = Offset(size.width / 2f, size.height / 2f)
            val topLeft = Offset(c.x - r, c.y - r)
            val arc = Size(r * 2f, r * 2f)
            drawCircle(ring.copy(alpha = RING_TRACK_ALPHA), radius = r, center = c, style = Stroke(w))
            val p = progress().coerceIn(0f, 1f)
            if (p > 0f) drawArc(ring, -90f, 360f * p, useCenter = false, topLeft = topLeft, size = arc, style = Stroke(w, cap = StrokeCap.Round))
            drawCircle(dot, radius = DOT_SIZE.toPx() / 2f, center = c)
        },
    )
}

/** The peek's corner radius. It is about 48 dp tall: two lines, and 5 dp above and below. */
internal val PEEK_CORNER = 22.dp
private val PEEK_TRAVEL = 16.dp
private const val PEEK_FROM_SCALE = 0.92f

/** The peek is fully shown at this share of the pull. */
private const val PEEK_SHOWN_AT = 0.5f

/** How far the peek has faded in at a pull of [p]: a smoothstep over the first half. */
private fun peekShown(p: Float): Float {
    val t = (p / PEEK_SHOWN_AT).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

private val RING_SIZE = 18.dp
private val RING_STROKE = 2.dp
private val DOT_SIZE = 8.dp
private const val RING_TRACK_ALPHA = 0.22f

/** The room between the peek and the status line over it, or the controls under it. */
internal val PEEK_GAP = 4.dp

/** The fastest a switch starts to grow, in progress per second. */
private const val MAX_GROW_VELOCITY = 6f

/** The most the transcript lifts away from the end the crown pulls past, at a full pull. */
internal val MAX_LIFT = 56.dp

/** The lift is at most this share of the room between the status line and the bottom controls. */
internal const val LIFT_SHARE = 0.6f

const val NEXT_SESSION = "Next session"
const val PREVIOUS_SESSION = "Previous session"

/** [NEXT_SESSION] and [PREVIOUS_SESSION] for accessibility services, toward the [neighbors] there are. */
internal fun Modifier.deckActions(deck: SessionDeck?, sid: String, neighbors: Neighbors): Modifier {
    if (deck == null || (neighbors.previous == null && neighbors.next == null)) return this
    return semantics {
        customActions = listOfNotNull(
            neighbors.previous?.let { CustomAccessibilityAction(PREVIOUS_SESSION) { deck.flow(sid, toNext = false) } },
            neighbors.next?.let { CustomAccessibilityAction(NEXT_SESSION) { deck.flow(sid, toNext = true) } },
        )
    }
}
