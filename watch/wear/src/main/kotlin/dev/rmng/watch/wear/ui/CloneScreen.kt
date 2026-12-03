package dev.rmng.watch.wear.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.compose.material3.onehandedgesture.OneHandedGestureIndicatorSize
import dev.rmng.watch.wear.ui.motion.AnimatedStatusDot
import dev.rmng.watch.wear.ui.motion.BezelHalo
import dev.rmng.watch.wear.ui.motion.ContainerTransformScope
import dev.rmng.watch.wear.ui.motion.DotState
import dev.rmng.watch.wear.ui.motion.HaloState
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.PressHaptic
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.ProvideLiveClock
import dev.rmng.watch.wear.ui.motion.ambientFill
import dev.rmng.watch.wear.ui.motion.border
import dev.rmng.watch.wear.ui.motion.collectAsHeldState
import dev.rmng.watch.wear.ui.motion.colors
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngType
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.Text
import dev.rmng.watch.shared.ChatRole
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.SessionCounts
import dev.rmng.watch.shared.asChatSnapshots
import dev.rmng.watch.wear.AppGraph
import dev.rmng.watch.wear.core.ChatUi
import dev.rmng.watch.wear.core.FleetModel
import dev.rmng.watch.wear.core.Format
import dev.rmng.watch.wear.core.OwnAction
import dev.rmng.watch.wear.core.Pinch
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.io.rememberVoice
import androidx.compose.foundation.layout.BoxWithConstraints
import dev.rmng.watch.wear.net.followRoute
import dev.rmng.watch.wear.net.reason
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Runs one server action and reports it in [notice]: "Sent", or the failure. A done action
 * plays the delivered haptic, as a sent message does, and a failed one the heavy click.
 */
open class ActionViewModel(protected val graph: AppGraph) : ViewModel() {
    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    protected fun act(done: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            _busy.value = true
            val shown = try {
                block()
                graph.haptics.play(Haptic.CONFIRM)
                done
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                graph.haptics.play(Haptic.HEAVY)
                "Failed: ${e.reason()}"
            } finally {
                _busy.value = false
            }
            _notice.value = shown
            delay(if (shown == done) NOTICE_MS else NOTICE_MS * 2)
            if (_notice.value == shown) _notice.value = null
        }
    }

    /** Shows [text] in the notice chip for a moment. */
    fun say(text: String) {
        viewModelScope.launch {
            _notice.value = text
            delay(NOTICE_MS * 2)
            if (_notice.value == text) _notice.value = null
        }
    }

    private companion object {
        const val NOTICE_MS = 4_000L
    }
}

class CloneViewModel(graph: AppGraph, val id: String) : ActionViewModel(graph) {
    val row: StateFlow<CloneRow?> = graph.fleet.summary.map { it?.clone(id) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, graph.fleet.summary.value?.clone(id))

    /** Whether the clone is in the summary's `attention` list: what the "need you" count counts. */
    val attention: StateFlow<Boolean> = graph.fleet.summary.map { id in it?.attention.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, id in graph.fleet.summary.value?.attention.orEmpty())

    /**
     * The last 3 host agent messages and its activity, live while the screen is shown. The
     * stream closes as soon as the screen stops, and moves when the transport changes.
     */
    val chat: StateFlow<ChatUi> = channelFlow {
        var ui = ChatUi()
        followRoute(
            routes = graph.connection.routeEpoch,
            open = { graph.api.chatEvents(id, tail = 3).asChatSnapshots() },
            onItem = { ui = ui.onSnapshot(it); send(ui); true },
            onFailure = { ui = ui.onFailure(it.reason()); send(ui); true },
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), ChatUi())

    fun talk(text: String) = act("Sent to the host agent") {
        graph.fleetBeats.owned(id, OwnAction.STARTS_RUN) { graph.api.sendChat(id, text) }
    }
    fun seen() = act("Marked seen") { graph.api.seen(id) }
    fun mute(muted: Boolean) = act(if (muted) "Muted" else "Unmuted") { graph.api.mute(id, muted) }
    fun activate() = act("Shown on the desk") { graph.api.activate(id) }
}

/** [onSessions] gets true when the clone has exactly one waiting session: the list opens it. */
@Composable
fun CloneScreen(
    id: String,
    onSessions: (openWaiting: Boolean) -> Unit,
    onChat: () -> Unit,
    onScreenshot: () -> Unit,
    onRemote: () -> Unit = {},
    transform: ContainerTransformScope? = null,
) {
    val graph = LocalContext.current.graph
    val vm = viewModel(key = "clone:$id") { CloneViewModel(graph, id) }
    val row by vm.row.collectAsHeldState()
    val attention by vm.attention.collectAsHeldState()
    val chat by vm.chat.collectAsHeldState()
    val notice by vm.notice.collectAsHeldState()
    val busy by vm.busy.collectAsHeldState()
    val voice = rememberVoice("Talk to the host agent") { text, _ -> vm.talk(text) }
    CloneView(
        id = id,
        row = row,
        attention = attention,
        chat = chat,
        notice = notice,
        busy = busy,
        actions = CloneActions(
            talk = vm::talk,
            sessions = { onSessions(row?.sessions?.waiting == 1) },
            chat = onChat,
            screenshot = onScreenshot,
            seen = vm::seen,
            mute = vm::mute,
            desk = vm::activate,
            remote = onRemote,
        ),
        transform = transform,
        voice = voice.ui(),
    )
}

/** What the clone screen's controls do. */
class CloneActions(
    /** Sends what the voice orb heard to the host agent. */
    val talk: (String) -> Unit = {},
    val sessions: () -> Unit = {},
    val chat: () -> Unit = {},
    val screenshot: () -> Unit = {},
    val seen: () -> Unit = {},
    val mute: (Boolean) -> Unit = {},
    val desk: () -> Unit = {},
    /** Opens the desk remote. */
    val remote: () -> Unit = {},
)

/**
 * One clone: its state and title (which fly in from the fleet card), its sessions, the host
 * agent's live activity, the other actions, and Speak always one tap away at the bottom edge.
 * Sessions comes right under the title, so its "1 waiting" line clears Speak on the 41 mm
 * screen too. A working clone has the busy halo sweeping the bezel. While a session waits, a
 * double pinch presses Sessions ([Pinch.clone]). [attention]: the clone is in the summary's
 * `attention` list. Pure: screenshot tests drive it.
 *
 * In ambient the buttons and the card are outlines, Speak hides and Show on desk's confirm steps
 * aside (DESIGN.md, "Ambient").
 */
@Composable
fun CloneView(
    id: String,
    row: CloneRow?,
    attention: Boolean,
    chat: ChatUi,
    notice: String?,
    busy: Boolean,
    actions: CloneActions,
    transform: ContainerTransformScope? = null,
    state: TransformingLazyColumnState = rememberTransformingLazyColumnState(),
    voice: VoiceUi = VoiceUi(),
    chrome: ThreadChrome = rememberThreadChrome(),
) {
    val motion = LocalMotion.current
    var confirmDesk by remember { mutableStateOf(false) }
    val dot = row?.let { DotState.of(FleetModel.dot(it, attention)) } ?: DotState.UNKNOWN
    val look = CloneLook.of(dot)
    val hostBusy = chat.chat?.busy == true || row?.host?.busy == true
    val activity = (chat.chat?.activity?.takeIf { chat.chat.busy } ?: row?.host?.activity?.takeIf { row.host.busy })
        ?.removePrefix("⚙")?.trim()
    val spec = rememberTransformationSpec()
    fun Modifier.shared(name: String, textScale: Float? = null) = transform?.run { sharedElement(name, textScale) } ?: this
    fun Modifier.reveal(i: Int) = transform?.run { revealed(i) } ?: this

    // The double pinch presses Sessions while a session waits, the button shows, and nothing
    // moves or stands over the screen.
    val pinchOn = LocalPinch.current.enabled
    val waits = pinchOn && (row?.sessions?.waiting ?: 0) > 0
    val latestRow by rememberUpdatedState(row)
    val front by rememberUpdatedState(pinchOn && transform?.moving != true && voice.request == null && !confirmDesk)
    val pinchSessions by remember(state, pinchOn) {
        derivedStateOf { pinchOn && Pinch.clone(latestRow, front, state.inPlainView("sessions")) }
    }
    val sessionsSpot = rememberPinchSpot("clone.sessions")

    ProvideLiveClock {
        BoxWithConstraints(Modifier.fillMaxSize()) {
          val screen = this
          val side = rowSide()
          Box(Modifier.fillMaxSize().then(with(chrome.orb) { Modifier.under() })) {
            // Its own time text: over the fleet, whose time sits lower, inside the ring.
            ScreenScaffold(scrollState = state, timeText = { RmngTimeText() }, scrollIndicator = { ListScrollIndicator(state) }) { padding ->
                val crown = rememberCardCrown(state)
                TransformingLazyColumn(
                    state = state,
                    modifier = crown.modifier,
                    contentPadding = PaddingValues(start = side, end = side, top = padding.calculateTopPadding() + 6.dp, bottom = SPEAK_CLEARANCE),
                    rotaryScrollableBehavior = crown.behavior,
                ) {
                    item(key = "header") {
                        Column(
                            Modifier.transformedHeight(this, spec).fillMaxWidth().padding(bottom = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                AnimatedStatusDot(dot, Modifier.shared("dot"), size = 12.dp)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    listOfNotNull(row?.let { Format.stateLabel(it, attention) } ?: "Not in the summary", row?.ticket).joinToString(Format.SEP),
                                    style = RmngType.LabelS,
                                    color = look.eyebrow,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.reveal(0),
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                row?.displayTitle ?: id,
                                style = RmngType.TitleL,
                                color = RmngColors.OnSurface,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                // The fleet row sets it in `t-title-m` over up to three lines: it
                                // flies at that font size, not at the row title's height.
                                modifier = Modifier.shared("title", TITLE_FROM_ROW),
                            )
                        }
                    }
                    item(key = "sessions") {
                        val counts = Format.sessionCounts(row?.sessions)
                        ActionButton(
                            label = "Sessions",
                            secondary = counts,
                            icon = Icons.List,
                            onClick = actions.sessions,
                            spec = spec,
                            modifier = Modifier.reveal(1),
                            primary = true,
                            accent = sessionsTint(row?.sessions),
                            pinch = sessionsSpot.takeIf { waits },
                            pinched = pinchSessions,
                        )
                    }
                    item(key = "activity") {
                        Row(
                            Modifier.transformedHeight(this, spec).fillMaxWidth().padding(horizontal = 10.dp).reveal(2),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            when {
                                activity != null -> CommandLine(activity, { RmngColors.WorkTx }, maxLines = 2)
                                chat.error != null -> Text(chat.error, style = RmngType.LabelS, color = RmngColors.WaitTx, textAlign = TextAlign.Center, maxLines = 2)
                                else -> Text(
                                    if (hostBusy) "Host agent working" else "Host agent idle",
                                    style = RmngType.LabelS,
                                    color = if (hostBusy) RmngColors.WorkTx else RmngColors.OnSurfaceVar,
                                )
                            }
                        }
                    }
                    item(key = "chat") {
                        HostChatCard(chat, actions.chat, spec, Modifier.reveal(3))
                    }
                    item(key = "shot") {
                        ActionButton(
                            label = "Screenshot",
                            secondary = if (row?.headless == true) "headless clone" else null,
                            icon = Icons.Image,
                            onClick = actions.screenshot,
                            enabled = row?.headless != true,
                            spec = spec,
                            modifier = Modifier.reveal(4),
                        )
                    }
                    item(key = "seen") {
                        ActionButton("Mark seen", null, Icons.Eye, actions.seen, spec, Modifier.reveal(5), enabled = !busy)
                    }
                    item(key = "mute") {
                        val muted = row?.muted == true
                        ActionButton(if (muted) "Unmute" else "Mute", null, if (muted) Icons.Bell else Icons.BellOff, { actions.mute(!muted) }, spec, Modifier.reveal(6), enabled = !busy && row != null)
                    }
                    item(key = "desk") {
                        ActionButton("Show on desk", null, Icons.Desktop, { confirmDesk = true }, spec, Modifier.reveal(7), enabled = !busy, outlined = true)
                    }
                    item(key = "remote") {
                        ActionButton("Desk remote", null, Icons.Remote, actions.remote, spec, Modifier.reveal(8), outlined = true)
                    }
                }
            }
            BezelHalo(if (dot == DotState.WORKING) HaloState.BUSY else HaloState.IDLE)
            // Speak to the host agent: the voice orb, as on a session.
            Box(Modifier.fillMaxSize().reveal(2)) {
                SpeakBar(
                    screen = screen,
                    shown = { 1f },
                    enabled = !busy,
                    orbOpen = voice.request != null,
                    chrome = chrome,
                    onSpeak = { from -> voice.speak(false, from) },
                    left = null,
                    right = null,
                )
            }
            NoticeChip(notice, Modifier.align(Alignment.BottomCenter).padding(bottom = SPEAK_CLEARANCE - 6.dp))
          }
          ThreadOrb(voice, row?.displayTitle ?: id, chrome) { text, _, _ -> actions.talk(text) }
        }
    }

    DeskConfirm(
        visible = confirmDesk,
        onDismiss = { confirmDesk = false },
        onConfirm = {
            confirmDesk = false
            actions.desk()
        },
    )
}

/** Show on desk's confirm. It steps aside while the screen is dimmed, and comes back on wake. */
@Composable
internal fun DeskConfirm(visible: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        visible = visible && !LocalAmbient.current.active,
        onDismissRequest = onDismiss,
        title = { Text("Show on desk?") },
        text = { Text("This switches the clone on every open desk and phone.", textAlign = TextAlign.Center) },
        confirmButton = { AlertDialogDefaults.ConfirmButton(onClick = onConfirm) },
        dismissButton = { AlertDialogDefaults.DismissButton(onClick = onDismiss) },
    )
}

/** Room under the list for the Speak edge button. */
private val SPEAK_CLEARANCE = 56.dp

/** The title's font size in the fleet row (`t-title-m`) over its size here (`t-title-l`). */
private val TITLE_FROM_ROW: Float get() = RmngType.TitleM.fontSize.value / RmngType.TitleL.fontSize.value

/**
 * The Sessions button's icon and count line in the color of the state they lead with: amber
 * when a session waits, blue when one is busy, grey otherwise.
 */
private fun sessionsTint(c: SessionCounts?): Color = when {
    c == null -> RmngColors.OnSurfaceVar
    c.waiting > 0 -> RmngColors.WaitTx
    c.busy > 0 -> RmngColors.WorkTx
    else -> RmngColors.OnSurfaceVar
}

private data class CloneLook(val eyebrow: Color) {
    companion object {
        fun of(dot: DotState): CloneLook = when (dot) {
            DotState.ATTENTION -> CloneLook(RmngColors.AttnTx)
            DotState.WORKING -> CloneLook(RmngColors.WorkTx)
            DotState.OFFLINE -> CloneLook(RmngColors.OffTx)
            DotState.UNKNOWN, DotState.WAITING -> CloneLook(RmngColors.WaitTx)
            DotState.IDLE -> CloneLook(RmngColors.OnSurfaceVar)
        }
    }
}

@Composable
private fun TransformingLazyColumnItemScope.ActionButton(
    label: String,
    secondary: String?,
    icon: ImageVector,
    onClick: () -> Unit,
    spec: TransformationSpec,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false,
    outlined: Boolean = false,
    accent: Color = RmngColors.OnSurfaceVar,
    /** The hint, which stands in for the icon. */
    pinch: PinchSpot? = null,
    /** The button takes the double pinch now. */
    pinched: Boolean = false,
) {
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK, enabled)
    val ambient = LocalAmbient.current
    PinchHaptics {
        Button(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier.transformedHeight(this, spec).fillMaxWidth()
                .pinch(pinch.takeIf { pinched && enabled }, label.lowercase(), press, onClick),
            colors = ambient.colors(when {
                outlined -> ButtonDefaults.outlinedButtonColors()
                primary -> ButtonDefaults.filledTonalButtonColors(
                    containerColor = RmngColors.Surface,
                    contentColor = RmngColors.OnSurface,
                    secondaryContentColor = accent,
                    iconColor = accent,
                )
                else -> ButtonDefaults.filledTonalButtonColors(
                    containerColor = RmngColors.Surface,
                    contentColor = RmngColors.OnSurface,
                    secondaryContentColor = RmngColors.OnSurfaceVar,
                    iconColor = RmngColors.OnSurfaceVar,
                )
            }),
            border = ambient.border(RmngColors.Surface, if (outlined) ButtonDefaults.outlinedButtonBorder(enabled = enabled) else null),
            transformation = SurfaceTransformation(spec),
            interactionSource = press,
            icon = {
                // The icon slot is 24 dp: the small hint.
                if (pinch != null) PinchHint(pinch, size = OneHandedGestureIndicatorSize.Small) { Box { ButtonIcon(icon, null) } } else ButtonIcon(icon, null)
            },
            label = { Text(label) },
            secondaryLabel = secondary?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        )
    }
}

@Composable
private fun TransformingLazyColumnItemScope.HostChatCard(chat: ChatUi, onClick: () -> Unit, spec: TransformationSpec, modifier: Modifier) {
    val messages = chat.chat?.messages?.takeLast(3).orEmpty()
    val ambient = LocalAmbient.current
    Card(
        onClick = onClick,
        modifier = modifier.transformedHeight(this, spec).fillMaxWidth(),
        transformation = SurfaceTransformation(spec),
        colors = ambient.colors(CardDefaults.cardColors(containerColor = RmngColors.SurfaceLow)),
        border = ambient.border(RmngColors.SurfaceLow),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Chat, contentDescription = null, tint = RmngColors.OnSurfaceVar, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(6.dp))
            Text("Host agent", style = RmngType.LabelS, color = RmngColors.OnSurfaceVar)
        }
        Spacer(Modifier.height(4.dp))
        if (messages.isEmpty()) {
            Text("No messages yet", style = RmngType.LabelS, color = RmngColors.OnSurfaceVar)
        }
        messages.forEach { m ->
            val mine = m.role == ChatRole.USER
            Text(
                m.text,
                style = RmngType.BodyM,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                color = if (mine) RmngColors.MineTx else RmngColors.OnSurface,
                textAlign = if (mine) TextAlign.End else TextAlign.Start,
                modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp),
            )
        }
    }
}

/** A [NoticeChip]'s colors. */
internal enum class NoticeTone(val surface: Color, val text: Color) {
    /** An action went through. */
    DONE(RmngColors.MineDeep, RmngColors.OnSurface),
    FAILED(RmngColors.AttnDeep, RmngColors.OnAttnDeep),

    /** The app could not go where it was asked. */
    WARN(RmngColors.WaitDeep, RmngColors.WaitTx),

    /** News with nothing done or wrong. */
    INFO(RmngColors.Surface, RmngColors.OnSurface),
    ;

    companion object {
        /** An action's notice: "Sent to the host agent", or "Failed: ..." */
        fun of(notice: String?): NoticeTone = if (notice?.startsWith("Failed") == true) FAILED else DONE
    }
}

/**
 * "Sent to the host agent" or the failure, rising above the edge button for a moment. In ambient
 * it is an outline with a black inside, so the rows under it do not show through.
 */
@Composable
internal fun NoticeChip(notice: String?, modifier: Modifier, tone: NoticeTone = NoticeTone.of(notice)) {
    val motion = LocalMotion.current
    var last by remember { mutableStateOf(notice) }
    var lastTone by remember { mutableStateOf(tone) }
    if (notice != null) {
        last = notice
        lastTone = tone
    }
    AnimatedVisibility(
        visible = notice != null,
        modifier = modifier,
        enter = slideInVertically(motion.settle()) { it } + fadeIn(motion.enter(Motion.SHORT_MS)),
        exit = slideOutVertically(motion.exit()) { it / 2 } + fadeOut(motion.exit(Motion.SHORT_MS)),
    ) {
        Text(
            last.orEmpty(),
            style = RmngType.LabelS,
            color = lastTone.text,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .padding(horizontal = 28.dp)
                .ambientFill(lastTone.surface, RoundedCornerShape(14.dp), opaque = true)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}
