package dev.rmng.watch.wear.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.zIndex
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.compose.material3.onehandedgesture.OneHandedGesturePriority
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.RmngHttpException
import dev.rmng.watch.shared.SessionEvent
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.shared.asSessionEvents
import dev.rmng.watch.wear.AppGraph
import dev.rmng.watch.wear.core.Ask
import dev.rmng.watch.wear.core.Format
import dev.rmng.watch.wear.core.Karaoke
import dev.rmng.watch.wear.core.Line
import dev.rmng.watch.wear.core.Link
import dev.rmng.watch.wear.core.Neighbors
import dev.rmng.watch.wear.core.OwnAction
import dev.rmng.watch.wear.core.Pinch
import dev.rmng.watch.wear.core.SendFailure
import dev.rmng.watch.wear.core.SessionPinch
import dev.rmng.watch.wear.core.SessionUi
import dev.rmng.watch.wear.core.Words
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.talk.TalkTarget
import dev.rmng.watch.wear.io.Reading
import dev.rmng.watch.wear.io.rememberVoice
import dev.rmng.watch.wear.net.followRoute
import dev.rmng.watch.wear.net.reason
import dev.rmng.watch.wear.ui.motion.collectAsHeldState
import dev.rmng.watch.wear.ui.motion.BezelHalo
import dev.rmng.watch.wear.ui.motion.ContainerTransformScope
import dev.rmng.watch.wear.ui.motion.FlightLayer
import dev.rmng.watch.wear.ui.motion.FlightStart
import dev.rmng.watch.wear.ui.motion.HaloState
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.ui.motion.LocalExpandOrigin
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.OrbTint
import dev.rmng.watch.wear.ui.motion.ProvideLiveClock
import dev.rmng.watch.wear.ui.motion.arrival
import dev.rmng.watch.wear.ui.motion.rememberArrival
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngType
import dev.rmng.watch.wear.ui.theme.lineBox
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.BoxScope
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** [seed]: the sessions list's card of this session, shown until the stream answers. */
class SessionViewModel(graph: AppGraph, val clone: String, val sid: String, seed: AgentSession? = null) : ActionViewModel(graph) {
    private val _ui = MutableStateFlow(SessionUi.seeded(seed))
    val ui: StateFlow<SessionUi> = _ui
    private var prefetching = false

    /**
     * Follows the session's event stream until the session ends or the caller is cancelled
     * (the screen runs it while it is started). It reopens on the new path when the transport
     * changes. New assistant text is read aloud when auto read is on.
     *
     * The stream is parsed, decoded and folded on [Dispatchers.Default], so a burst of records
     * never stalls a frame or the crown. Only the speech queue runs on the main thread.
     */
    suspend fun run() = withContext(Dispatchers.Default) {
        if (_ui.value.link == Link.ENDED) return@withContext
        followRoute(
            routes = graph.connection.routeEpoch,
            open = { graph.api.sessionEvents(clone, sid, tail = TAIL, full = true).asSessionEvents() },
            onItem = { e ->
                val before = _ui.value.fresh
                _ui.update { it.onEvent(e) }
                // A Talk call has the speaker: nothing is read aloud during it.
                if (e is SessionEvent.Record && graph.prefs.value.autoRead && !graph.talk.busy) {
                    val now = _ui.value
                    val said = now.fresh.filter { it !in before }.mapNotNull { key -> now.freshSaid(key)?.let { key to it.text } }
                    if (said.isNotEmpty()) withContext(Dispatchers.Main) { said.forEach { (key, text) -> graph.speaker.enqueue(text, key) } }
                }
                _ui.value.link != Link.ENDED
            },
            onFailure = { e ->
                _ui.update { it.onFailure((e as? RmngHttpException)?.status, e.reason()) }
                _ui.value.link != Link.ENDED
            },
        )
    }

    /**
     * Loads the newest records once, ahead of the stream, so a switch to this session shows its
     * transcript on its first frame. A failed load can be asked for again.
     */
    fun prefetch() {
        if (prefetching || _ui.value.view.records.isNotEmpty()) return
        prefetching = true
        viewModelScope.launch {
            try {
                val detail = withContext(Dispatchers.Default) { graph.api.session(clone, sid, tail = TAIL, full = true) }
                _ui.update { it.prefetched(detail) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                prefetching = false
            }
        }
    }

    /** Sends [text]: its bubble shows at once at the end of the thread. Returns the bubble's key. */
    fun send(text: String, now: Boolean): String {
        var key = ""
        _ui.update { ui -> ui.send(text, now).also { key = it.second }.first }
        post(key, text, now)
        return key
    }

    fun retry(key: String) {
        val s = _ui.value.outbox[key] ?: return
        _ui.update { it.retrying(key) }
        post(key, s.text, s.now)
    }

    /** Sends a bubble's text. The run it starts is the operator's own, so it plays no fleet haptic. */
    private fun post(key: String, text: String, now: Boolean) {
        viewModelScope.launch {
            try {
                val r = graph.fleetBeats.owned(clone, OwnAction.STARTS_RUN) { graph.api.sendToSession(clone, sid, text, now) }
                _ui.update { it.sent(key, r.via) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A 409 says why in its first line: no tmux pane and no socket, or a dialog
                // open that typed text would answer.
                _ui.update { it.ended(key, SendFailure.of(e)) }
            }
        }
    }

    fun key(name: String) = act("Pressed ${KEY_NAMES[name] ?: name}") {
        graph.fleetBeats.owned(clone, if (name == ESC_KEY) OwnAction.ENDS_RUN else OwnAction.STARTS_RUN) {
            graph.api.sendKeys(clone, sid, listOf(name))
        }
    }

    fun toggle(key: String) = _ui.update { it.toggle(key) }

    /** Starts a Talk call about this session. Reading aloud stops: the call has the speaker. */
    fun talk() {
        graph.speaker.stop()
        val title = _ui.value.view.session?.displayTitle ?: sid.take(8)
        graph.talk.start(TalkTarget(clone, sid, title))
    }

    fun stopReading() = graph.speaker.stop()

    override fun onCleared() {
        graph.speaker.stop()
    }

    companion object {
        const val TAIL = 24
        private val KEY_NAMES = mapOf(ESC_KEY to "Esc")
    }
}

/**
 * The number keys the watch offers for permission prompts and menus: one per option of a
 * question (2 to [Ask.MAX_OPTIONS]), else 1 to 3. Esc is the edge button under them.
 */
fun numberKeys(ask: Ask?): List<String> {
    val n = ask?.options?.size?.takeIf { it > 0 }?.coerceIn(2, Ask.MAX_OPTIONS) ?: 3
    return (1..n).map { "$it" }
}

/** The tmux name of the Esc edge button's key. */
const val ESC_KEY = "Escape"

/** What the session screen's controls do. */
class SessionActions(
    /** Sends a message and returns its bubble's key. */
    val send: (text: String, now: Boolean) -> String? = { _, _ -> null },
    val retry: (key: String) -> Unit = {},
    val key: (String) -> Unit = {},
    val toggle: (String) -> Unit = {},
    /** Starts a Talk call about the session (asking for the microphone first). */
    val talk: () -> Unit = {},
    val stopReading: () -> Unit = {},
    /** Opens the clone in the web app on the phone. Null: the thread offers no Open on phone. */
    val openOnPhone: (() -> Unit)? = null,
)

/**
 * The view model of [sid], kept by the destination the session opened in, so a session the
 * deck comes back to shows its transcript at once. [seed] counts only when it is created.
 */
@Composable
fun sessionViewModel(clone: String, sid: String, seed: AgentSession? = null): SessionViewModel {
    val graph = LocalContext.current.graph
    return viewModel(key = "session:$clone/$sid") { SessionViewModel(graph, clone, sid, seed) }
}

/**
 * One agent session, live. In a [SessionDeck], only the [active] session streams: one that
 * stops being shown stops its stream and cannot read aloud after the switch.
 */
@Composable
fun SessionScreen(
    clone: String,
    sid: String,
    transform: ContainerTransformScope? = null,
    seed: AgentSession? = null,
    active: Boolean = true,
    deck: SessionDeck? = null,
) {
    val graph = LocalContext.current.graph
    val vm = sessionViewModel(clone, sid, seed)
    val ui by vm.ui.collectAsHeldState()
    val notice by vm.notice.collectAsHeldState()
    val busy by vm.busy.collectAsHeldState()
    val prefs by graph.prefs.collectAsHeldState()
    val speaking by graph.speaker.speaking.collectAsHeldState()
    val reading by graph.speaker.reading.collectAsHeldState()

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(vm, lifecycle, active) {
        if (active) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { vm.run() }
    }
    // The screen can close while its view model lives on (it opens over the sessions list):
    // reading aloud ends with the screen, unless the deck already moved on to another session.
    val shownAtDispose by rememberUpdatedState(active)
    androidx.compose.runtime.DisposableEffect(vm) { onDispose { if (shownAtDispose) vm.stopReading() } }

    // The view model outlives the screen: rows that arrived while it showed before never play again.
    val chrome = rememberThreadChrome(played = ui.fresh)
    val title = ui.view.session?.displayTitle ?: sid.take(8)
    val voice = rememberVoice("Say to $title", prefs.quickReplies) { text, now -> chrome.fromSpeak(vm.send(text, now), text) }
    val now = rememberNow()
    val handoff = rememberPhoneHandoff()
    // A Talk call about this session shows over it.
    val call by graph.talk.call.collectAsHeldState()
    val talking = call?.takeIf { it.target.clone == clone && it.target.sid == sid }
    val talk = rememberTalkStart(onStart = vm::talk, onRefused = { vm.say("Talk needs the microphone") })

    SessionView(
        ui = ui,
        sid = sid,
        now = now,
        notice = notice,
        busy = busy,
        quickReplies = prefs.quickReplies,
        reading = reading,
        speaking = speaking,
        voice = voice.ui(),
        actions = SessionActions(
            send = vm::send,
            retry = vm::retry,
            key = vm::key,
            toggle = vm::toggle,
            talk = talk,
            stopReading = vm::stopReading,
            openOnPhone = { handoff.open(clone) },
        ),
        chrome = chrome,
        transform = transform,
        deck = deck,
        active = active,
        talkOpen = talking != null,
    )
    if (talking != null && active) TalkOverlay(talking, ui.view.session)
    HandoffDialogs(handoff)
}

/**
 * One agent session, live (Session.dc.html, Waiting.dc.html): the busy halo on the bezel, the
 * agent and state fixed at the top, the transcript under it (headed by the session's title)
 * following its newest record, and Speak with Interrupt and Talk one tap away. A waiting
 * session turns the halo amber and scrolls its question to the top: the numbered options, then
 * the number keys, rising, "Talk it through", and Esc as the edge button, which grows as the
 * list reaches its end.
 * Speak opens the voice orb, and what the operator says lands in the thread as a green bubble.
 * In a [deck], "Next session" and "Previous session" move to the neighbors in the sessions list.
 * A tool result longer than the watch shows ends with Open on phone ([SessionActions.openOnPhone]).
 * A double pinch goes to the newest row, then presses Speak, and on a waiting session starts
 * Talk ([Pinch.session]), only while the session is [active] and no call covers it
 * ([talkOpen]). Pure: screenshot tests drive it.
 */
@Composable
fun SessionView(
    ui: SessionUi,
    sid: String,
    now: Long,
    notice: String?,
    busy: Boolean,
    quickReplies: List<String>,
    reading: Reading?,
    speaking: Boolean,
    voice: VoiceUi,
    actions: SessionActions,
    chrome: ThreadChrome = rememberThreadChrome(),
    transform: ContainerTransformScope? = null,
    state: TransformingLazyColumnState = rememberTransformingLazyColumnState(),
    deck: SessionDeck? = null,
    active: Boolean = true,
    talkOpen: Boolean = false,
) {
    val motion = LocalMotion.current
    val haptics = LocalHaptics.current
    val session = ui.view.session
    val title = session?.displayTitle ?: sid.take(8)
    val canSend = session?.canSend == true && ui.link != Link.ENDED
    val ask = Ask.of(session)
    val waitingKeys = ask != null && session?.keys == true && ui.link != Link.ENDED
    // Talk needs the server: not while the stream is down or the session ended.
    val canTalk = session != null && ui.link != Link.ENDED && ui.link != Link.RETRYING
    val rows = ui.rows
    val spec = rememberTransformationSpec()
    val scope = rememberCoroutineScope()
    var repliesOpen by remember { mutableStateOf(false) }
    fun Modifier.shared(name: String, textScale: Float? = null) = transform?.run { sharedElement(name, textScale) } ?: this
    fun Modifier.reveal(i: Int) = transform?.run { revealed(i) } ?: this

    // Until the agent answers, the operator's own message is the newest row: the thread ends
    // on it and on how its delivery stands (sending, Maybe sent, Retry), so the quick replies
    // step aside and the list follows the bubble, not the chips.
    val awaitingReply = (rows.lastOrNull() as? Line.Prompt)?.send != null
    val chips = canSend && ask == null && quickReplies.isNotEmpty() && session.status != SessionStatus.BUSY && !awaitingReply
    val status = statusLine(ui, session, canSend)
    val keys = numberKeys(ask)
    val askItems = if (ask != null) 1 + ask.options.size + (if (waitingKeys) 1 else 0) + (if (canTalk) 1 else 0) else 0
    val itemCount = ITEMS_BEFORE_ROWS + rows.size + askItems + (if (status != null) 1 else 0) + (if (chips) 1 else 0)
    val follow = rememberThreadFollow(
        state,
        keys = rows.map { it.key },
        itemCount = itemCount,
        // A question scrolls itself into place (below): the thread does not follow it to the end.
        // A send that turns "Maybe sent" or fails grows its row: the thread follows that too.
        change = listOf(rows.lastOrNull()?.key, rows.size, chips, (rows.lastOrNull() as? Line.Prompt)?.send?.stage),
        // The operator's message and its delivery: from the bubble's top when they are too tall
        // to show whole (the 41 mm screen, "Maybe sent" with its reason).
        keepTop = rows.lastOrNull()?.takeIf { awaitingReply }?.key,
        keepTopInset = RECORD_GAP,
        // A question keeps the place its scroll gives it while rows arrive above it.
        hold = ask != null,
        onSettled = { chrome.arrivals.settle() },
    )
    fun sendNow(text: String, now: Boolean, start: (String) -> FlightStart?) {
        val key = actions.send(text, now) ?: return
        start(key)?.let { chrome.deck.launch(key, text, it) }
        scope.launch {
            // The bubble's row lays out on the next frame: then follow it down.
            delay(16)
            follow.toEnd()
        }
    }

    // The double pinch: back to the newest row first, then Speak. A waiting session's pinch
    // starts Talk. Read only while it is on, so a watch without it never recomposes for it.
    val pinchOn = LocalPinch.current.enabled
    val pinch = if (!pinchOn) SessionPinch.NONE else Pinch.session(
        shown = active && transform?.moving != true,
        loading = rows.isEmpty() && ui.link == Link.CONNECTING,
        covered = voice.request != null || repliesOpen || talkOpen,
        waiting = ask != null,
        following = follow.stick,
        canSpeak = canSend && !busy,
        canTalk = canTalk,
    )
    val speakSpot = rememberPinchSpot("session.speak")
    val talkSpot = rememberPinchSpot("session.talk")
    val endSpot = rememberPinchSpot("session.end", OneHandedGesturePriority.Scrollable)

    // Interrupt, Speak and Talk: lowered and faded while the session waits.
    val bar = animateFloatAsState(if (waitingKeys) 0f else 1f, if (waitingKeys) motion.exit(Motion.SHORT_MS) else motion.settle(), label = "bar")
    // The list shows below the controls' top only once they are gone, so a question scrolling
    // into place never runs under or over them.
    val below = remember { Animatable(if (waitingKeys) 1f else 0f) }
    LaunchedEffect(waitingKeys) {
        if (waitingKeys) {
            snapshotFlow { bar.value }.first { it <= BAR_GONE }
            below.animateTo(1f, motion.enter(Motion.MICRO_MS))
        } else {
            below.animateTo(0f, motion.exit(Motion.MICRO_MS))
        }
    }

    // Reading aloud: bring the message being read into view, while the thread follows. An
    // operator reading further up stays where they are, and so does a question at the top.
    val readKey = reading?.key
    val currentRows by rememberUpdatedState(rows)
    LaunchedEffect(readKey) {
        if (readKey == null) return@LaunchedEffect
        follow.awaitQuiet()
        val i = currentRows.indexOfFirst { it.key == readKey }
        if (i < 0 || !follow.stick || follow.hold || state.layoutInfo.visibleItems.any { it.key == readKey }) return@LaunchedEffect
        follow.own { state.animateScrollToItem(i + ITEMS_BEFORE_ROWS) }
    }

    val neighbors = deck?.neighbors(sid) ?: Neighbors.NONE
    val deckActions = remember(deck, sid, neighbors) { Modifier.deckActions(deck, sid, neighbors) }
    // The crown's pull toward a neighbor waits while the transcript loads, the orb or the reply
    // sheet is open, a bubble flies, a notice shows, or the session is not fully open (it is
    // still growing from its card, or a back gesture shows the list).
    val busyScreen = rememberUpdatedState((rows.isEmpty() && ui.link == Link.CONNECTING) || voice.request != null || repliesOpen || notice != null || talkOpen)
    val origin = LocalExpandOrigin.current
    val peekCorner = with(LocalDensity.current) { PEEK_CORNER.toPx() }
    val pull = remember(deck, sid, state, chrome, origin, peekCorner) {
        deck?.let { PullSlot(it, sid, state, peekCorner) { busyScreen.value || chrome.deck.inFlight || !origin.hidden } }
    }
    if (pull != null) {
        LaunchedEffect(pull) { snapshotFlow { pull.blockedNow }.collect { if (it) pull.deck.drop(pull) } }
        // A record moved the end: the operator sees it first, and a new stop at the end arms again.
        LaunchedEffect(pull) { snapshotFlow { state.canScrollForward }.collect { if (it) pull.deck.drop(pull) } }
    }
    ProvideLiveClock {
        BoxWithConstraints(Modifier.fillMaxSize().tapAnywhere(speaking) { actions.stopReading() }.then(deckActions)) {
            val screen = this
            val density = LocalDensity.current
            val geometry = with(density) { remember(maxWidth, maxHeight) { SpeakGeometry.of(maxWidth.toPx(), maxHeight.toPx(), this) } }
            // Session.dc.html, at 2 px per dp: the status line 34 dp down, the transcript 26 dp in
            // from the sides, ending 8 dp over the side buttons.
            val statusTop = maxHeight * STATUS_TOP
            val listTop = maxHeight * LIST_TOP
            val sideGap = maxWidth * LIST_SIDE
            val clearance = with(density) { (constraints.maxHeight - geometry.transcriptBottom).toDp() }
            val askTop = density.askTop(maxHeight)
            // A question scrolls to the top of the screen, under the status line.
            val askIndex = ITEMS_BEFORE_ROWS + rows.size
            val currentAskIndex by rememberUpdatedState(askIndex)
            // The scroll may wait past a drop of the wrist: it moves as the screen is then.
            val currentMotion by rememberUpdatedState(motion)
            // The transcript lifts away from the end the crown pulls past, out of the peek's way.
            val lift = with(density) {
                if (pull == null || motion.reduced) 0f else minOf(MAX_LIFT.toPx(), LIFT_SHARE * (geometry.transcriptBottom - (statusTop + STATUS_HEIGHT).toPx()))
            }
            val lifts = remember(pull, lift) {
                if (pull == null || lift <= 0f) Modifier else Modifier.graphicsLayer { translationY = -pull.deck.pullOf(pull.sid) * lift }
            }
            LaunchedEffect(ask?.question, ask?.options, ask != null) {
                if (ask == null) return@LaunchedEffect
                // Its items lay out on the next frame. It goes after the thread's first jump to
                // its end, which would undo it, and waits while the operator scrolls. Rows that
                // load meanwhile move its index.
                snapshotFlow { state.layoutInfo.totalItemsCount }.first { it > currentAskIndex }
                follow.awaitOpen()
                follow.awaitQuiet()
                follow.own {
                    if (state.layoutInfo.visibleItems.none { it.key == ASK_KEY }) state.scrollToItem(currentAskIndex)
                    val item = state.layoutInfo.visibleItems.firstOrNull { it.key == ASK_KEY } ?: return@own
                    val by = (item.offset - askTop).toFloat()
                    if (currentMotion.reduced) state.scroll { scrollBy(by) } else state.animateScrollBy(by, currentMotion.settle())
                    // The spring may stop a pixel short: land exactly.
                    val rest = state.layoutInfo.visibleItems.firstOrNull { it.key == ASK_KEY }?.let { (it.offset - askTop).toFloat() } ?: 0f
                    if (rest != 0f) state.scroll { scrollBy(rest) }
                }
            }
            Box(Modifier.fillMaxSize().then(with(chrome.orb) { Modifier.under() })) {
                val esc: @Composable BoxScope.() -> Unit = {
                    if (waitingKeys) EscEdgeButton(enabled = !busy, onEsc = { actions.key(ESC_KEY) })
                }
                // No scroll indicator: at 3 o'clock it would sit on the halo (TOKENS.md: content
                // never passes over a ring).
                ScreenScaffold(scrollState = state, timeText = {}, edgeButton = esc, scrollIndicator = null) { padding ->
                    val bottom = if (waitingKeys) padding.calculateBottomPadding() else clearance
                    val peekTop = statusTop + STATUS_HEIGHT + PEEK_GAP
                    val peekBottom = bottom + PEEK_GAP
                    // Rows dissolve as they near the peek, never running under it.
                    val cut: () -> Float = { pull?.cut() ?: 0f }
                    val cutShown: () -> Float = { pull?.bandCleared() ?: 0f }
                    Box(
                        Modifier
                            .fillMaxSize()
                            .threadFade(top = statusTop + STATUS_HEIGHT, bottom = clearance, below = { below.value }, cut = cut, cutShown = cutShown)
                            .then(if (ask != null) Modifier.lens(screen.maxWidth / 2 - WAIT_LENS_CLEAR - WAIT_LENS_FADE, screen.maxWidth / 2 - WAIT_LENS_CLEAR) else Modifier),
                    ) {
                        TransformingLazyColumn(
                            state = state,
                            modifier = lifts.crownInput(follow.crown).then(pull?.modifier ?: Modifier).nestedScroll(follow.input),
                            contentPadding = PaddingValues(start = sideGap, end = sideGap, top = listTop, bottom = bottom),
                            // Each item carries its own gap above it: records, options and keys differ.
                            verticalArrangement = Arrangement.spacedBy(0.dp),
                            rotaryScrollableBehavior = rememberCrownBehavior(state),
                        ) {
                            item(key = "title") {
                                // The session's title heads its transcript and scrolls with it.
                                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                                    Text(
                                        title,
                                        style = RmngType.TitleL,
                                        color = RmngColors.OnSurface,
                                        textAlign = TextAlign.Center,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.shared("title", TITLE_FROM_CARD),
                                    )
                                }
                            }
                            for ((i, line) in rows.withIndex()) {
                                val prev = rows.getOrNull(i - 1)
                                // A bubble, agent text, a tool line and a note reuse only their own kind's slots.
                                item(key = line.key, contentType = line::class) {
                                    ThreadRow(
                                        line = line,
                                        firstOfRun = line.sidechain && (prev == null || !prev.sidechain || prev.agent != line.agent),
                                        ui = ui,
                                        reading = reading,
                                        chrome = chrome,
                                        spec = spec,
                                        actions = actions,
                                        modifier = Modifier.reveal(1),
                                    )
                                }
                            }
                            if (ask != null) {
                                item(key = ASK_KEY) {
                                    Box(Modifier.itemMorph(this, spec).padding(top = RECORD_GAP).animateItem(fadeInSpec = motion.enter(), placementSpec = motion.settle(IntOffset(1, 1)), fadeOutSpec = motion.exit())) {
                                        AskCard(ask)
                                    }
                                }
                                ask.options.forEachIndexed { i, option ->
                                    item(key = "opt:$i") {
                                        AskOption(
                                            i + 1,
                                            option,
                                            Modifier.itemMorph(this, spec)
                                                .padding(top = if (i == 0) FIRST_OPTION_GAP else OPTION_GAP)
                                                .animateItem(fadeInSpec = motion.enter(), placementSpec = motion.settle(IntOffset(1, 1)), fadeOutSpec = motion.exit()),
                                        )
                                    }
                                }
                                if (waitingKeys) {
                                    item(key = "keys") {
                                        // The key row is wider than the transcript: 188 dp of the 228 dp screen.
                                        val keysWidth = screen.maxWidth * KEYS_WIDTH + KEY_TOUCH_GAP
                                        KeyRow(
                                            keys = keys,
                                            enabled = !busy,
                                            onKey = actions.key,
                                            width = keysWidth,
                                            // Widened before the morph's layer, which clips to its bounds.
                                            modifier = Modifier.widen(keysWidth).itemMorph(this, spec).padding(top = KEYS_GAP).fillMaxWidth(),
                                        )
                                    }
                                }
                                if (canTalk) {
                                    item(key = "talk") {
                                        TalkChip(
                                            onTalk = actions.talk,
                                            pinch = talkSpot.takeIf { pinch == SessionPinch.TALK },
                                            modifier = Modifier.itemMorph(this, spec).padding(top = KEYS_GAP),
                                        )
                                    }
                                }
                            }
                            status?.let { (text, color) ->
                                item(key = "status") {
                                    Text(
                                        text,
                                        style = RmngType.LabelS,
                                        color = color,
                                        textAlign = TextAlign.Center,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = RECORD_GAP).fillMaxWidth().animateItem(fadeInSpec = motion.enter(), placementSpec = motion.settle(IntOffset(1, 1)), fadeOutSpec = motion.exit()),
                                    )
                                }
                            }
                            if (chips) {
                                item(key = "chips") {
                                    ReplyChips(
                                        replies = quickReplies,
                                        enabled = !busy,
                                        onSend = { text, bounds -> sendNow(text, false) { FlightStart.Chip(bounds, RmngColors.Surface, bounds.height / 2f) } },
                                        onMore = { repliesOpen = true },
                                        modifier = Modifier.padding(top = RECORD_GAP).reveal(3).animateItem(fadeInSpec = motion.enter(), placementSpec = motion.settle(IntOffset(1, 1)), fadeOutSpec = motion.exit()),
                                    )
                                }
                            }
                        }
                    }
                    // Over the thread and outside its fade and lens, which would dim and clip it.
                    // The scaffold places its content without aligning it: the peeks get a box.
                    if (pull != null) {
                        Box(Modifier.fillMaxSize()) {
                            FlowPeeks(pull, neighbors, now, top = peekTop, bottom = peekBottom, side = sideGap)
                        }
                    }
                }

                // The list opens at its end, so its title is above the fold: the card's title
                // leaves for it, fading as the session grows.
                val titleInList by remember { derivedStateOf { state.layoutInfo.visibleItems.any { it.key == "title" } } }
                if (transform != null && transform.moving && transform.hasPart("title") && !titleInList) {
                    Text(
                        title,
                        style = RmngType.TitleL,
                        color = RmngColors.OnSurface,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = listTop + RECORD_GAP, start = sideGap, end = sideGap)
                            .then(with(transform) { Modifier.departing("title", TITLE_FROM_CARD) }),
                    )
                }

                StatusLine(session, ask, ui.link, now, screen, Modifier.align(Alignment.TopCenter).padding(top = statusTop), shared = { name, scale -> shared(name, scale) }, reveal = { reveal(it) })

                // Speak covers the halo's bottom at rest (Session.dc.html). While the controls
                // fade and lower, the halo passes over them, so it does not tint through them.
                val lowering by remember { derivedStateOf { bar.value < 1f } }
                BezelHalo(
                    when {
                        ui.link == Link.ENDED -> HaloState.IDLE
                        session?.status == SessionStatus.BUSY -> HaloState.BUSY
                        session?.status == SessionStatus.WAITING -> HaloState.WAITING
                        else -> HaloState.IDLE
                    },
                    Modifier.zIndex(if (lowering) 1f else 0f),
                )

                // The bottom: Interrupt, Speak and Talk. A waiting session lowers them: its
                // keys are in the list and Esc is the edge button.
                BottomControls(
                    screen = screen,
                    bar = { bar.value },
                    canSend = canSend,
                    busy = busy,
                    speaking = speaking,
                    orbOpen = voice.request != null,
                    chrome = chrome,
                    onSpeak = { now, from -> voice.speak(now, from) },
                    canTalk = canTalk,
                    onTalk = actions.talk,
                    onStopReading = actions.stopReading,
                    modifier = Modifier.reveal(2),
                    pinch = speakSpot.takeIf { pinch == SessionPinch.SPEAK },
                )

                UnseenPill(follow, bottom = clearance - 4.dp)
                NoticeChip(notice, Modifier.align(Alignment.BottomCenter).padding(bottom = clearance + 2.dp))
                if (pinch == SessionPinch.TALK) {
                    // The chip may be out of view: the pinch still starts Talk, which sends nothing.
                    PinchAction(talkSpot, "talk it through") {
                        haptics.play(Haptic.CLICK)
                        actions.talk()
                    }
                }
                if (pinch == SessionPinch.TO_END) {
                    PinchAction(endSpot, "go to the newest message") {
                        haptics.play(Haptic.CLICK)
                        scope.launch { follow.toEnd() }
                    }
                    PinchScrollHint(endSpot, state)
                }
            }

            // A pinch sends only what does not answer a question or a prompt.
            ThreadOrb(voice, title, chrome, pinch = ask == null && canSend) { text, now, orb ->
                sendNow(text, now) { FlightStart.Orb(orb, if (now) OrbTint.INTERRUPT else OrbTint.SPEAK) }
            }

            if (repliesOpen) {
                ReplySheet(
                    replies = quickReplies,
                    enabled = canSend && !busy,
                    onSend = { text, now, from -> sendNow(text, now) { FlightStart.Chip(from, RmngColors.Surface, 26f * screen.density()) } },
                    onType = { now -> voice.keyboard(now) },
                    onClose = { repliesOpen = false },
                )
            }

            // Over the orb and the reply list: the bubble leaves them as they clear.
            FlightLayer(chrome.deck) { text, surface -> OperatorBubble(text, surface = surface) }
        }
    }
}

/** Items before the first transcript row: the title. */
private const val ITEMS_BEFORE_ROWS = 1

/** The title's font size on the sessions card (`t-title-m`) over its size here (`t-title-l`). */
private val TITLE_FROM_CARD: Float get() = RmngType.TitleM.fontSize.value / RmngType.TitleL.fontSize.value

/** The bottom controls count as gone below this share of their presence. */
private const val BAR_GONE = 0.01f

private const val ASK_KEY = "ask"

private fun BoxWithConstraintsScope.density(): Float = constraints.maxWidth / maxWidth.value

/** The status line's top and height: Session.dc.html's y 68 to 100 px on the 456 px face. */
private const val STATUS_TOP = 68f / 456f
private val STATUS_HEIGHT = 16.dp

/** The transcript's first line, when scrolled to the top: y 110 px. */
private const val LIST_TOP = 110f / 456f

/** The transcript's sides: x 52 to 404 px. */
private const val LIST_SIDE = 52f / 456f

/** Waiting.dc.html: the question's top, y 116 px. */
private const val ASK_TOP = 116f / 456f

/** Where the ask item's top rests on a screen [height] tall: the record gap over its question. */
internal fun Density.askTop(height: Dp): Int = (height * ASK_TOP - RECORD_GAP).roundToPx()

/** Records 10 dp apart; options 8 dp apart, the first 18 dp under the question; keys 12 dp under the options. */
private val RECORD_GAP = 10.dp
private val OPTION_GAP = 8.dp
private val FIRST_OPTION_GAP = 18.dp
private val KEYS_GAP = 12.dp

/** The key row's width at most, as a share of the screen: three 60 dp keys 4 dp apart on the 228 dp screen. */
private const val KEYS_WIDTH = 188f / 228f

/** Each key's touch area takes half the 4 dp gap on each side, so the row is one gap wider. */
private val KEY_TOUCH_GAP = 4.dp

/** Lays the content out [width] wide, centered on this item, when that is wider than the item. */
private fun Modifier.widen(width: androidx.compose.ui.unit.Dp): Modifier = layout { measurable, constraints ->
    val w = maxOf(constraints.maxWidth, width.roundToPx())
    val placeable = measurable.measure(constraints.copy(minWidth = w, maxWidth = w))
    layout(constraints.maxWidth, placeable.height) { placeable.place((constraints.maxWidth - w) / 2, 0) }
}

/** Waiting.dc.html's lens: clear 9 dp inside the edge, inside the halo, fading over 5 dp. */
private val WAIT_LENS_CLEAR = 9.dp
private val WAIT_LENS_FADE = 5.dp

/** The line under the thread: the stream's state, or why nothing can be sent. */
private fun statusLine(ui: SessionUi, session: AgentSession?, canSend: Boolean): Pair<String, Color>? = when {
    ui.link == Link.ENDED -> (ui.error ?: "The session ended") to RmngColors.OnSurfaceVar
    ui.link == Link.RETRYING -> (ui.error ?: "Reconnecting") to RmngColors.Wait
    ui.rows.isEmpty() && ui.link == Link.CONNECTING -> "Loading the transcript" to RmngColors.OnSurfaceVar
    session != null && !canSend -> "Read only: no tmux pane or messaging socket" to RmngColors.OnSurfaceVar
    else -> null
}

/**
 * The list morph for an item of a question (Waiting.dc.html): each option shrinks and fades at
 * the curved edges, like a card.
 */
private fun Modifier.itemMorph(scope: TransformingLazyColumnItemScope, spec: TransformationSpec): Modifier =
    with(scope) { transformedHeight(scope, spec).contentMorph(scope, spec) }

@Composable
private fun TransformingLazyColumnItemScope.ThreadRow(
    line: Line,
    firstOfRun: Boolean,
    ui: SessionUi,
    reading: Reading?,
    chrome: ThreadChrome,
    spec: TransformationSpec,
    actions: SessionActions,
    modifier: Modifier,
) {
    val motion = LocalMotion.current
    val fresh = line.key in ui.fresh
    val enters = remember(line.key) { chrome.arrivals.enters(line.key, fresh) }
    val slot = remember(line.key) { if (enters) chrome.arrivals.slot() else 0 }
    val arrival = rememberArrival(enters, slot)
    // Session.dc.html: transcript rows are plain text. They fade out under the status line
    // (threadFade), not at the list's edges.
    val rowModifier = modifier
        .padding(top = RECORD_GAP)
        .animateItem(fadeInSpec = null, placementSpec = motion.settle(IntOffset(1, 1)), fadeOutSpec = motion.exit())
        .arrival(arrival, motion)
    val body: @Composable () -> Unit = {
        when (line) {
            is Line.Prompt -> if (line.operator || line.send != null) {
                val send = line.send
                SentMessage(
                    text = line.text,
                    send = send,
                    landing = if (send != null) with(chrome.deck) { Modifier.landing(send.key) } else Modifier,
                    hidden = send != null && chrome.deck.flying(send.key),
                    onRetry = { send?.let { actions.retry(it.key) } },
                )
            } else {
                OtherPrompt(line)
            }
            is Line.Said -> {
                val spokenWord = spokenWordOf(line, reading)
                SaidText(
                    line,
                    reveal = chrome.arrivals.types(line.key, fresh),
                    onRevealed = { chrome.arrivals.typed(line.key) },
                    spokenWord = spokenWord,
                )
            }
            is Line.Tool -> ToolChip(line, expanded = line.key in ui.expanded, onToggle = { actions.toggle(line.key) }, onOpenOnPhone = actions.openOnPhone)
            is Line.Note -> NoteLine(line.text)
        }
    }
    Box(rowModifier) {
        if (line.sidechain) Sidechain(line.agent, firstOfRun) { body() } else body()
    }
}

/** The shown word of [line] TextToSpeech is on, or -1 when [reading] is not this line. */
@Composable
private fun spokenWordOf(line: Line.Said, reading: Reading?): Int {
    if (reading == null || reading.key != line.key) return -1
    val map = remember(line.text, reading.spoken) { Karaoke.align(line.text, reading.spoken) }
    val spans = remember(reading.spoken) { Words.spans(reading.spoken) }
    if (reading.start < 0) return map.firstOrNull { it >= 0 } ?: 0
    return Karaoke.shownWord(map, spans, reading.start)
}

/**
 * The status line, fixed at the top (Session.dc.html, `t-label-s`): the agent's mark and
 * "Claude · busy 4 min", or "Waiting · question" in amber. A line that does not fit between
 * the round screen's sides at its height drops its first words: a waiting line drops
 * "Waiting ·" (the amber halo already says it), and the agent's line drops the agent's name
 * (its mark already says it), so the 41 mm screen never cuts the time at the bezel.
 *
 * Opened from a sessions card, the mark and the state fly from the card's own.
 */
@Composable
private fun StatusLine(
    session: AgentSession?,
    ask: Ask?,
    link: Link,
    now: Long,
    screen: BoxWithConstraintsScope,
    modifier: Modifier,
    shared: Modifier.(String, Float?) -> Modifier,
    reveal: Modifier.(Int) -> Modifier,
) {
    val motion = LocalMotion.current
    val inset = statusInset(screen)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val room = with(density) { (screen.maxWidth - inset * 2).roundToPx() }
    fun fits(text: String, extra: Int = 0) = measurer.measure(text, RmngType.LabelS, maxLines = 1).size.width + extra <= room
    Row(
        modifier.fillMaxWidth().padding(horizontal = inset),
        horizontalArrangement = Arrangement.spacedBy(STATUS_GAP, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (ask != null) {
            val full = ask.eyebrow
            val fitsFull = remember(full, room) { fits(full) }
            Text(
                if (fitsFull) full else ask.kind.replaceFirstChar { it.uppercase() },
                style = RmngType.LabelS,
                color = RmngColors.WaitTx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.lineBox(RmngType.LabelS).reveal(0),
            )
        } else {
            AgentMark(session?.agent ?: Agent.UNKNOWN, Modifier.shared("agent", null), size = STATUS_MARK)
            val (full, color) = headerState(session, link, now, withAgent = true)
            val mark = with(density) { (STATUS_MARK + STATUS_GAP).roundToPx() }
            val text = if (remember(full, room) { fits(full, mark) }) full else headerState(session, link, now, withAgent = false).first
            val tint by androidx.compose.animation.animateColorAsState(color, motion.timed(Motion.SHORT_MS), label = "header tint")
            Text(text, style = RmngType.LabelS, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.lineBox(RmngType.LabelS).shared("status", 1f))
        }
    }
}

private val STATUS_MARK = 14.dp
private val STATUS_GAP = 6.dp

/**
 * The status line's side inset: the width the round screen loses at the line's top, plus a
 * margin, and at least [STATUS_SIDE].
 */
private fun statusInset(screen: BoxWithConstraintsScope): androidx.compose.ui.unit.Dp {
    val r = minOf(screen.maxWidth, screen.maxHeight).value / 2f
    val y = screen.maxHeight.value * STATUS_TOP
    val dy = r - y
    val half = sqrt((r * r - dy * dy).coerceAtLeast(0f))
    return (r - half + STATUS_MARGIN).dp.coerceAtLeast(STATUS_SIDE)
}

/** The status line's side padding. */
private val STATUS_SIDE = 24.dp
private const val STATUS_MARGIN = 4f

/**
 * "Claude · busy 4 min" and its color. Without [withAgent], the sessions card's form: "Busy ·
 * 4 min".
 */
private fun headerState(session: AgentSession?, link: Link, now: Long, withAgent: Boolean): Pair<String, Color> {
    if (session == null) return (if (link == Link.RETRYING) "Reconnecting" else "Connecting") to RmngColors.OnSurfaceVar
    val agent = Format.agentLabel(session.agent)
    val ago = session.since?.let { Format.agoWords(now, it) }?.takeIf { it != "now" }
    fun line(state: String): String =
        if (withAgent) "$agent · $state" + (ago?.let { " $it" } ?: "") else listOfNotNull(state.replaceFirstChar { it.uppercase() }, ago).joinToString(Format.SEP)
    if (link == Link.ENDED) return line("ended") to RmngColors.OnSurfaceVar
    return when (session.status) {
        SessionStatus.BUSY -> line("busy") to RmngColors.WorkTx
        SessionStatus.IDLE -> line("idle") to RmngColors.OnSurfaceVar
        SessionStatus.WAITING -> (if (withAgent) "$agent · waiting" else "Waiting") to RmngColors.WaitTx
        SessionStatus.SHELL -> (if (withAgent) "$agent · shell" else "Shell") to RmngColors.OnSurfaceVar
        SessionStatus.UNKNOWN -> agent to RmngColors.OnSurfaceVar
    }
}


/**
 * Speak with Interrupt and Talk on its shoulders (Session.dc.html, Talk in Read aloud's place).
 * While the session waits they lower out of the way: the keys are in the list, Esc is the edge
 * button, and Talk is a chip under the keys.
 */
@Composable
private fun BottomControls(
    screen: BoxWithConstraintsScope,
    bar: () -> Float,
    canSend: Boolean,
    busy: Boolean,
    speaking: Boolean,
    orbOpen: Boolean,
    chrome: ThreadChrome,
    onSpeak: (now: Boolean, from: Rect?) -> Unit,
    canTalk: Boolean,
    onTalk: () -> Unit,
    onStopReading: () -> Unit,
    modifier: Modifier,
    pinch: PinchSpot?,
) {
    Box(modifier.fillMaxSize()) {
        SpeakBar(
            screen = screen,
            shown = bar,
            enabled = canSend && !busy,
            orbOpen = orbOpen,
            chrome = chrome,
            onSpeak = { from -> onSpeak(false, from) },
            pinch = pinch,
            left = { m ->
                SideButton("Interrupt and speak", RmngColors.AttnDeep, onClick = { b -> onSpeak(true, b) }, enabled = canSend && !busy, size = SIDE_BUTTON, touch = SIDE_BUTTON, modifier = m) {
                    Icon(Icons.Halt, contentDescription = null, tint = RmngColors.AttnHi, modifier = Modifier.size(20.dp))
                }
            },
            right = { m -> TalkButton(speaking, canTalk, onTalk, onStopReading, m) },
        )
    }
}
