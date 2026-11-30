package dev.rmng.watch.wear.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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
import dev.rmng.watch.shared.ChatRole
import dev.rmng.watch.shared.asChatSnapshots
import dev.rmng.watch.wear.AppGraph
import dev.rmng.watch.wear.core.ChatRow
import dev.rmng.watch.wear.core.ChatUi
import dev.rmng.watch.wear.core.Karaoke
import dev.rmng.watch.wear.core.Link
import dev.rmng.watch.wear.core.OwnAction
import dev.rmng.watch.wear.core.SendFailure
import dev.rmng.watch.wear.core.Words
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.io.Reading
import dev.rmng.watch.wear.io.rememberVoice
import dev.rmng.watch.wear.net.followRoute
import dev.rmng.watch.wear.net.reason
import dev.rmng.watch.wear.ui.motion.collectAsHeldState
import dev.rmng.watch.wear.ui.motion.BezelHalo
import dev.rmng.watch.wear.ui.motion.FlightLayer
import dev.rmng.watch.wear.ui.motion.FlightStart
import dev.rmng.watch.wear.ui.motion.GlyphState
import dev.rmng.watch.wear.ui.motion.HaloState
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.OrbTint
import dev.rmng.watch.wear.ui.motion.ProvideLiveClock
import dev.rmng.watch.wear.ui.motion.RevealText
import dev.rmng.watch.wear.ui.motion.StatusGlyph
import dev.rmng.watch.wear.ui.motion.arrival
import dev.rmng.watch.wear.ui.motion.rememberArrival
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngType
import dev.rmng.watch.wear.ui.theme.lineBox
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HostChatViewModel(graph: AppGraph, private val id: String) : ActionViewModel(graph) {
    private val _ui = MutableStateFlow(ChatUi())
    val ui: StateFlow<ChatUi> = _ui

    /**
     * Follows the thread while the screen is started, on the path the app is on. The stream is
     * parsed, decoded and folded on [Dispatchers.Default]. Only the speech queue runs on the
     * main thread.
     */
    suspend fun run() = withContext(Dispatchers.Default) {
        followRoute(
            routes = graph.connection.routeEpoch,
            open = { graph.api.chatEvents(id, tail = TAIL).asChatSnapshots() },
            onItem = { s ->
                val before = _ui.value.fresh
                _ui.update { it.onSnapshot(s) }
                if (graph.prefs.value.autoRead) {
                    val now = _ui.value
                    val said = now.rows.filter { it.key in now.fresh && it.key !in before }
                    if (said.isNotEmpty()) withContext(Dispatchers.Main) { said.forEach { graph.speaker.enqueue(it.text, it.key) } }
                }
                true
            },
            onFailure = { e ->
                _ui.update { it.onFailure(e.reason()) }
                true
            },
        )
    }

    /** Sends [text]: its bubble shows at once. Returns the bubble's key. */
    fun send(text: String): String {
        var key = ""
        _ui.update { ui -> ui.send(text).also { key = it.second }.first }
        post(key, text)
        return key
    }

    fun retry(key: String) {
        val s = _ui.value.outbox[key] ?: return
        _ui.update { it.retrying(key) }
        post(key, s.text)
    }

    private fun post(key: String, text: String) {
        viewModelScope.launch {
            try {
                graph.fleetBeats.owned(id, OwnAction.STARTS_RUN) { graph.api.sendChat(id, text) }
                _ui.update { it.sent(key) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update { it.ended(key, SendFailure.of(e)) }
            }
        }
    }

    fun stop() = act("Stopped") {
        graph.fleetBeats.owned(id, OwnAction.ENDS_RUN) { graph.api.abortChat(id) }
    }

    /** Reads the newest host agent message aloud, or stops reading. */
    fun readAloud() {
        if (graph.speaker.speaking.value) {
            graph.speaker.stop()
            return
        }
        _ui.value.rows.lastOrNull { it.role == ChatRole.ASSISTANT && it.text.isNotBlank() }?.let { graph.speaker.speak(it.text, it.key) }
    }

    fun stopReading() = graph.speaker.stop()

    override fun onCleared() {
        graph.speaker.stop()
    }

    companion object {
        const val TAIL = 20
    }
}

/** What the host chat screen's controls do. */
class HostChatActions(
    val send: (String) -> String? = { null },
    val retry: (String) -> Unit = {},
    val stop: () -> Unit = {},
    val readAloud: () -> Unit = {},
    val stopReading: () -> Unit = {},
)

/** The host agent thread, newest at the bottom, with the voice orb, Stop and Read aloud. */
@Composable
fun HostChatScreen(id: String) {
    val graph = LocalContext.current.graph
    val vm = viewModel(key = "chat:$id") { HostChatViewModel(graph, id) }
    val ui by vm.ui.collectAsHeldState()
    val notice by vm.notice.collectAsHeldState()
    val busy by vm.busy.collectAsHeldState()
    val speaking by graph.speaker.speaking.collectAsHeldState()
    val reading by graph.speaker.reading.collectAsHeldState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(vm, lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { vm.run() } }
    val chrome = rememberThreadChrome()
    val title = graph.fleet.summary.value?.clone(id)?.displayTitle ?: id
    val voice = rememberVoice("Talk to the host agent") { text, _ -> chrome.fromSpeak(vm.send(text), text) }
    HostChatView(
        ui = ui,
        title = title,
        notice = notice,
        busy = busy,
        reading = reading,
        speaking = speaking,
        voice = voice.ui(),
        actions = HostChatActions(vm::send, vm::retry, vm::stop, vm::readAloud, vm::stopReading),
        chrome = chrome,
    )
}

/**
 * The host agent (pi-web assistant) thread in the session screen's language: the busy halo
 * while it works, what it is doing as a live tool line, its replies typing out as they
 * arrive, the operator's messages as green glass, and Speak opening the voice orb. Stop sits
 * on Speak's left shoulder while it works, Read aloud on the right. Pure: screenshot tests
 * drive it.
 */
@Composable
fun HostChatView(
    ui: ChatUi,
    title: String,
    notice: String?,
    busy: Boolean,
    reading: Reading?,
    speaking: Boolean,
    voice: VoiceUi,
    actions: HostChatActions,
    chrome: ThreadChrome = rememberThreadChrome(),
    state: TransformingLazyColumnState = rememberTransformingLazyColumnState(),
) {
    val motion = LocalMotion.current
    val spec = rememberTransformationSpec()
    val scope = rememberCoroutineScope()
    val rows = ui.rows
    val working = ui.chat?.busy == true
    val activity = ui.chat?.activity?.takeIf { working }?.removePrefix("⚙")?.trim()
    val status = when {
        ui.error != null && ui.link == Link.RETRYING -> ui.error to RmngColors.WaitTx
        ui.chat == null -> "Loading the thread" to RmngColors.OnSurfaceVar
        rows.isEmpty() -> "No messages yet. Say something." to RmngColors.OnSurfaceVar
        else -> null
    }
    val itemCount = 1 + rows.size + (if (working) 1 else 0) + (if (status != null) 1 else 0)
    val follow = rememberThreadFollow(
        state,
        keys = rows.map { it.key },
        itemCount = itemCount,
        change = listOf(rows.lastOrNull()?.key, rows.size, working),
        onSettled = { chrome.arrivals.settle() },
    )
    fun sendNow(text: String, start: (String) -> FlightStart?) {
        val key = actions.send(text) ?: return
        start(key)?.let { chrome.deck.launch(key, text, it) }
        scope.launch {
            delay(16)
            follow.toEnd()
        }
    }

    ProvideLiveClock {
        BoxWithConstraints(Modifier.fillMaxSize().tapAnywhere(speaking) { actions.stopReading() }) {
            val screen = this
            val density = LocalDensity.current
            // The session screen's layout (Session.dc.html): the status line 34 dp down, the
            // thread under it headed by the title, ending 8 dp over the side buttons.
            val geometry = with(density) { remember(maxWidth, maxHeight) { SpeakGeometry.of(maxWidth.toPx(), maxHeight.toPx(), this) } }
            val clearance = with(density) { (constraints.maxHeight - geometry.transcriptBottom).toDp() }
            val statusTop = maxHeight * (68f / 456f)
            val sideGap = maxWidth * (52f / 456f)
            Box(Modifier.fillMaxSize().then(with(chrome.orb) { Modifier.under() })) {
                ScreenScaffold(scrollState = state, timeText = {}, scrollIndicator = { ListScrollIndicator(state) }) { _ ->
                    Box(Modifier.fillMaxSize().threadFade(top = statusTop + 16.dp, bottom = clearance)) {
                        TransformingLazyColumn(
                            state = state,
                            modifier = Modifier.crownInput(follow.crown).nestedScroll(follow.input),
                            contentPadding = PaddingValues(start = sideGap, end = sideGap, top = screen.maxHeight * (110f / 456f), bottom = clearance),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            rotaryScrollableBehavior = rememberCrownBehavior(state),
                        ) {
                            item(key = "start") {
                                Text(
                                    title,
                                    style = RmngType.TitleL,
                                    color = RmngColors.OnSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            for (row in rows) {
                                item(key = row.key) { ChatRowItem(row, ui, reading, chrome, spec, actions) }
                            }
                            if (working) {
                                item(key = "activity") {
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .animateItem(fadeInSpec = motion.enter(), placementSpec = motion.settle(IntOffset(1, 1)), fadeOutSpec = motion.exit()),
                                        verticalAlignment = Alignment.Top,
                                    ) {
                                        StatusGlyph(GlyphState.RUNNING, size = 14.dp, modifier = Modifier.padding(top = 1.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text(activity ?: "Working", style = RmngType.Code, color = RmngColors.WorkTx, maxLines = 2, overflow = TextOverflow.Ellipsis)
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
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                    }
                }

                Row(
                    Modifier.align(Alignment.TopCenter).padding(top = statusTop, start = 30.dp, end = 30.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Chat, contentDescription = null, tint = if (working) RmngColors.WorkTx else RmngColors.OnSurfaceVar, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (working) "Host agent · working" else "Host agent",
                        style = RmngType.LabelS,
                        color = if (working) RmngColors.WorkTx else RmngColors.OnSurfaceVar,
                        maxLines = 1,
                        modifier = Modifier.lineBox(RmngType.LabelS),
                    )
                }

                BezelHalo(if (working) HaloState.BUSY else HaloState.IDLE)

                SpeakBar(
                    screen = screen,
                    shown = { 1f },
                    enabled = !busy,
                    orbOpen = voice.request != null,
                    chrome = chrome,
                    onSpeak = { from -> voice.speak(false, from) },
                    left = if (working) { m ->
                        SideButton("Stop the host agent", RmngColors.AttnDeep, onClick = { actions.stop() }, enabled = !busy, size = SIDE_BUTTON, touch = SIDE_BUTTON, modifier = m) {
                            Icon(Icons.Halt, contentDescription = null, tint = RmngColors.AttnHi, modifier = Modifier.size(20.dp))
                        }
                    } else null,
                    right = { m -> ReadAloudButton(speaking, actions.readAloud, m) },
                )
                UnseenPill(follow, bottom = clearance - 4.dp)
                NoticeChip(notice, Modifier.align(Alignment.BottomCenter).padding(bottom = clearance + 2.dp))
            }

            ThreadOrb(voice, title, chrome) { text, _, orb -> sendNow(text) { FlightStart.Orb(orb, OrbTint.SPEAK) } }
            FlightLayer(chrome.deck) { text, surface -> OperatorBubble(text, surface = surface) }
        }
    }
}

@Composable
private fun TransformingLazyColumnItemScope.ChatRowItem(
    row: ChatRow,
    ui: ChatUi,
    reading: Reading?,
    chrome: ThreadChrome,
    spec: TransformationSpec,
    actions: HostChatActions,
) {
    val motion = LocalMotion.current
    val fresh = row.key in ui.fresh
    val enters = remember(row.key) { chrome.arrivals.enters(row.key, fresh) }
    val slot = remember(row.key) { if (enters) chrome.arrivals.slot() else 0 }
    val arrival = rememberArrival(enters, slot)
    // Plain thread rows, as on a session: they fade under the status line, not at the edges.
    Box(
        Modifier
            .animateItem(fadeInSpec = null, placementSpec = motion.settle(IntOffset(1, 1)), fadeOutSpec = motion.exit())
            .arrival(arrival, motion),
    ) {
        if (row.role == ChatRole.USER) {
            val send = row.send
            SentMessage(
                text = row.text,
                send = send,
                landing = if (send != null) with(chrome.deck) { Modifier.landing(send.key) } else Modifier,
                hidden = send != null && chrome.deck.flying(send.key),
                onRetry = { send?.let { actions.retry(it.key) } },
            )
        } else {
            val spoken = if (reading?.key == row.key) {
                val map = remember(row.text, reading.spoken) { Karaoke.align(row.text, reading.spoken) }
                val spans = remember(reading.spoken) { Words.spans(reading.spoken) }
                if (reading.start < 0) map.firstOrNull { it >= 0 } ?: 0 else Karaoke.shownWord(map, spans, reading.start)
            } else {
                -1
            }
            RevealText(
                text = row.text,
                style = RmngType.Read,
                color = RmngColors.OnSurface,
                reveal = chrome.arrivals.types(row.key, fresh),
                onRevealed = { chrome.arrivals.typed(row.key) },
                spokenWord = spoken,
                startDelayMs = 140,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
