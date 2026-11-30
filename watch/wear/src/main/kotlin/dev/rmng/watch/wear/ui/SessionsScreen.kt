package dev.rmng.watch.wear.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.SweepGradientShader
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.compose.material3.onehandedgesture.OneHandedGesturePriority
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.wear.core.FleetModel
import dev.rmng.watch.wear.core.Pinch
import dev.rmng.watch.wear.core.SessionFlow
import dev.rmng.watch.wear.core.Format
import dev.rmng.watch.wear.net.reason
import dev.rmng.watch.wear.ui.motion.AnimatedStatusDot
import dev.rmng.watch.wear.ui.motion.DotState
import dev.rmng.watch.wear.ui.motion.ExpandSource
import dev.rmng.watch.wear.ui.motion.GlyphState
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.ui.motion.AmbientColorPainter
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import dev.rmng.watch.wear.ui.motion.KeepTicking
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.border
import dev.rmng.watch.wear.ui.motion.LiveClock
import dev.rmng.watch.wear.ui.motion.LocalExpandOrigin
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.MorphingLoader
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.MotionSpec
import dev.rmng.watch.wear.ui.motion.PressHaptic
import dev.rmng.watch.wear.ui.motion.ProvideLiveClock
import dev.rmng.watch.wear.ui.motion.StatusGlyph
import dev.rmng.watch.wear.ui.motion.currentLiveClock
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngType
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn

data class SessionsUi(val sessions: List<AgentSession>? = null, val error: String? = null)

/**
 * Polls the clone's sessions ([fetch], GET /api/hosts/:id/sessions) every 3 s while the screen
 * is shown and no session is open over it ([pause]). It stops as soon as the screen stops, and
 * polls again at once on return.
 *
 * Paused, the list holds still, so an open session's neighbors keep their order. A list paused
 * before its first load (a session restored over it after the process died) loads once.
 *
 * Dimmed in ambient ([dimmed]), the screen shows news only on a tick, so the list loads once as
 * it dims and once per tick instead of polling. It polls again at once on wake.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionsViewModel(private val fetch: suspend () -> List<AgentSession>) : ViewModel() {
    private val paused = MutableStateFlow(false)
    private val tick = MutableStateFlow<Int?>(null)
    private var last = SessionsUi()

    val state: StateFlow<SessionsUi> = combine(paused, tick, ::Pair).flatMapLatest { (off, dimTick) ->
        when {
            off -> if (last.sessions == null) flow { emit(load()) } else emptyFlow()
            dimTick != null -> flow { emit(load()) }
            else -> flow {
                while (true) {
                    emit(load())
                    delay(POLL_MS)
                }
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(0), SessionsUi())

    private suspend fun load(): SessionsUi {
        last = try {
            SessionsUi(fetch())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            last.copy(error = e.reason())
        }
        return last
    }

    /** True while a session is open over the list: it has its own stream, so the poll waits. */
    fun pause(on: Boolean) {
        paused.value = on
    }

    /** The ambient tick the dimmed screen is on, or null while it is lit. */
    fun dimmed(tick: Int?) {
        this.tick.value = tick
    }

    companion object {
        const val POLL_MS = 3_000L
    }
}

/**
 * The sessions list of [SessionsDestination], under the session open over it. [openWaiting]:
 * open the one waiting session as soon as the first list shows exactly one, so a question is
 * one tap from the clone screen. [front]: no session is open over the list.
 */
@Composable
fun SessionsScreen(
    ui: SessionsUi,
    title: String,
    onSession: (String) -> Unit,
    covered: Boolean = false,
    openWaiting: Boolean = false,
    state: TransformingLazyColumnState = rememberTransformingLazyColumnState(),
    front: Boolean = true,
) {
    // Decided once, on the first list: "pending" until then, then the session to open or none.
    var autoState by rememberSaveable { mutableStateOf(if (openWaiting) AUTO_PENDING else AUTO_DONE) }
    var autoOpen by rememberSaveable { mutableStateOf<String?>(null) }
    val sessions = ui.sessions
    LaunchedEffect(sessions != null) {
        if (autoState != AUTO_PENDING || sessions == null) return@LaunchedEffect
        autoState = AUTO_DONE
        autoOpen = sessions.singleOrNull { it.status == SessionStatus.WAITING }?.id
    }
    SessionsView(
        ui,
        title,
        rememberNow(),
        onSession = { sid ->
            autoOpen = null
            onSession(sid)
        },
        covered = covered,
        autoOpen = autoOpen,
        state = state,
        front = front,
    )
}

private const val AUTO_PENDING = "pending"
private const val AUTO_DONE = "done"

/** The card colors of each session state, from Main.dc.html's rows. */
internal data class CardLook(val surface: Color, val eyebrow: Color, val title: Color) {
    companion object {
        fun of(s: AgentSession): CardLook = when (s.status) {
            SessionStatus.BUSY -> CardLook(RmngColors.Surface, RmngColors.WorkTx, RmngColors.OnSurface)
            SessionStatus.WAITING -> CardLook(RmngColors.WaitDeep, RmngColors.WaitTx, RmngColors.OnSurface)
            else -> CardLook(RmngColors.SurfaceLow, RmngColors.OnSurfaceVar, RmngColors.OnSurface)
        }
    }
}

/**
 * The agent sessions of one clone: a card per session with its live dot, a halo running
 * around the card while the session is busy, what it runs or asks, and its last words. Cards
 * rise in with a stagger on open and move on the settle spring when their order changes. A
 * tap opens the session grown from its card. The card of [autoOpen] opens itself once it has
 * risen in. While the list is [front], a double pinch opens the first waiting session
 * ([Pinch.sessions]). Pure: screenshot tests drive it.
 *
 * In ambient each card is an outline in its state's color, without the halo.
 */
@Composable
fun SessionsView(
    ui: SessionsUi,
    title: String,
    now: Long,
    onSession: (String) -> Unit,
    covered: Boolean = false,
    autoOpen: String? = null,
    state: TransformingLazyColumnState = rememberTransformingLazyColumnState(),
    front: Boolean = true,
) {
    val motion = LocalMotion.current
    val spec = rememberTransformationSpec()
    val origin = LocalExpandOrigin.current
    val entry = remember { FirstScreenful() }
    // A lazy list key must be unique, and the open session moves through this same order.
    val sessions = remember(ui.sessions) { SessionFlow.order(ui.sessions) }
    if (sessions != null) entry.first(sessions.map { it.id })

    // The double pinch opens the first waiting session. Its card carries the hint while it
    // leads, and takes the pinch in plain view. Out of view, the list takes it and brings the
    // card to the middle first.
    val pinchOn = LocalPinch.current.enabled
    val firstWaiting = if (pinchOn) sessions?.firstOrNull { it.status == SessionStatus.WAITING }?.id else null
    val latestSessions by rememberUpdatedState(sessions)
    val latestFront by rememberUpdatedState(front)
    val pinchTo by remember(state, pinchOn) {
        derivedStateOf { if (pinchOn) Pinch.sessions(latestSessions, latestFront) { state.inPlainView("s:$it") } else null }
    }
    val waitingSpot = rememberPinchSpot("sessions.waiting")
    val bringSpot = rememberPinchSpot("sessions.bring", OneHandedGesturePriority.Scrollable)
    val bring = pinchTo?.takeIf { !it.open }
    val haptics = LocalHaptics.current
    val scope = rememberCoroutineScope()

    ProvideLiveClock(enabled = !covered) {
        val side = rowSide()
        val crown = rememberCardCrown(state)
        ScreenScaffold(scrollState = state, scrollIndicator = { PinchListIndicator(bringSpot.takeIf { bring != null }, state) }) { padding ->
            if (bring != null) {
                val title = sessions?.firstOrNull { it.id == bring.id }?.displayTitle.orEmpty()
                PinchAction(bringSpot, "show $title") {
                    haptics.play(Haptic.CLICK)
                    SessionFlow.sessionItemIndex(ui.sessions, ui.error, bring.id)?.let { i -> scope.launch { state.bringToMiddle(i, motion.reduced) } }
                }
            }
            TransformingLazyColumn(
                state = state,
                modifier = crown.modifier,
                contentPadding = PaddingValues(start = side, end = side, top = padding.calculateTopPadding() + 2.dp, bottom = padding.calculateBottomPadding() + 8.dp),
                rotaryScrollableBehavior = crown.behavior,
            ) {
                item(key = "head") {
                    Column(Modifier.transformedHeight(this, spec).contentMorph(this, spec).fillMaxWidth().padding(bottom = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Sessions", style = RmngType.LabelS, color = RmngColors.OnSurfaceVar)
                        Spacer(Modifier.height(2.dp))
                        Text(title, style = RmngType.TitleL, color = RmngColors.OnSurface, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                    }
                }
                if (sessions.isNullOrEmpty()) {
                    item(key = "empty") {
                        AnimatedContent(
                            targetState = when {
                                sessions == null && ui.error == null -> 0
                                sessions == null -> 1
                                else -> 2
                            },
                            transitionSpec = { (fadeIn(motion.enter()) + scaleIn(motion.settle(), initialScale = 0.92f)) togetherWith fadeOut(motion.exit()) },
                            modifier = Modifier.transformedHeight(this, spec).fillMaxWidth().padding(top = 8.dp),
                            contentAlignment = Alignment.TopCenter,
                            label = "sessions empty",
                        ) { m ->
                            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                                when (m) {
                                    0 -> MorphingLoader(size = 40.dp)
                                    1 -> Text(ui.error ?: "", style = RmngType.LabelS, color = RmngColors.WaitTx, textAlign = TextAlign.Center, maxLines = 3)
                                    else -> {
                                        StatusGlyph(GlyphState.STILL, size = 22.dp)
                                        Spacer(Modifier.height(4.dp))
                                        Text("No agent sessions in this clone", style = RmngType.LabelS, color = RmngColors.OnSurfaceVar, textAlign = TextAlign.Center)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    // SessionFlow.sessionItemIndex counts these items: keep the two in step.
                    if (ui.error != null) {
                        item(key = "error") { InfoLine(ui.error, spec, color = RmngColors.WaitTx, maxLines = 2) }
                    }
                    itemsIndexed(sessions, key = { _, s -> "s:" + s.id }) { i, s ->
                        SessionCard(
                            s = s,
                            index = i,
                            // A card first laid out under an open session, as the list follows
                            // the session on screen, is already in place when the list shows.
                            rises = entry.rises(s.id) && !covered,
                            now = now,
                            spec = spec,
                            motion = motion,
                            opensItself = s.id == autoOpen,
                            onOpen = { source, color, corner ->
                                origin.launch(s.id, source, color, corner)
                                onSession(s.id)
                            },
                            pinch = waitingSpot.takeIf { s.id == firstWaiting },
                            pinched = pinchTo?.let { it.open && it.id == s.id } == true,
                        )
                    }
                }
            }
        }
    }
}

/** The sessions of the first load rise in with the stagger, once. Later ones fade in. */
@Stable
private class FirstScreenful {
    private var initial: Set<String>? = null
    private val done = HashSet<String>()

    fun first(ids: List<String>) {
        if (initial == null) initial = ids.take(Motion.STAGGER_CAP + 4).toSet()
    }

    fun rises(id: String): Boolean = initial?.contains(id) == true && done.add(id)
}

@Composable
private fun TransformingLazyColumnItemScope.SessionCard(
    s: AgentSession,
    index: Int,
    rises: Boolean,
    now: Long,
    spec: TransformationSpec,
    motion: MotionSpec,
    opensItself: Boolean,
    onOpen: (ExpandSource, Color, Float) -> Unit,
    /** The hint, on the first waiting session. */
    pinch: PinchSpot? = null,
    /** The card takes the double pinch now. */
    pinched: Boolean = false,
) {
    val look = CardLook.of(s)
    val ambient = LocalAmbient.current
    val dot = DotState.of(FleetModel.sessionDot(s))
    val surface by animateColorAsState(look.surface, motion.timed(Motion.SHORT_MS), label = "card surface")
    val eyebrow by animateColorAsState(look.eyebrow, motion.timed(Motion.SHORT_MS), label = "card eyebrow")
    val busyState = animateFloatAsState(if (s.status == SessionStatus.BUSY) 1f else 0f, motion.timed(Motion.MEDIUM_MS), label = "card halo")
    val busy by busyState
    val source = remember { ExpandSource() }
    val corner = with(LocalDensity.current) { 26.dp.toPx() }
    // An open session the deck moved to closes into this card.
    val origin = LocalExpandOrigin.current
    DisposableEffect(origin, s.id, source) {
        origin.register(s.id, source, { surface }, corner)
        onDispose { origin.unregister(s.id, source) }
    }
    val rise = remember(s.id) { Animatable(if (rises) 0f else 1f) }
    LaunchedEffect(rise) {
        if (rise.value < 1f) {
            delay(motion.stagger(index).toLong())
            rise.animateTo(1f, motion.settle())
        }
    }
    val open by rememberUpdatedState(onOpen)
    if (opensItself) {
        LaunchedEffect(Unit) {
            // Once the card stands in its place, so the session grows from where it is.
            snapshotFlow { rise.value >= 1f && !rise.isRunning }.first { it }
            withFrameNanos { }
            open(source, surface, corner)
        }
    }
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK)
    val clock = currentLiveClock()
    val haloShown by remember { derivedStateOf { busyState.value > 0f } }
    KeepTicking(clock, haloShown)
    // "4 min" never breaks: a status too wide for the 41 mm card wraps after "Busy ·".
    val status = buildList {
        add(Format.sessionStatus(s))
        s.since?.let { add(Format.agoWords(now, it).replace(' ', '\u00A0')) }
    }.joinToString(Format.SEP)
    PinchHaptics {
        Button(
            onClick = { onOpen(source, surface, corner) },
            containerPainter = remember(surface, ambient) { AmbientColorPainter(surface, ambient) },
            border = ambient.border(
                when (s.status) {
                    SessionStatus.BUSY -> RmngColors.Work
                    SessionStatus.WAITING -> RmngColors.WaitDeep
                    else -> look.surface
                },
            ),
            modifier = Modifier
                .animateItem(fadeInSpec = motion.enter(Motion.MEDIUM_MS), placementSpec = motion.settle(IntOffset(1, 1)), fadeOutSpec = motion.exit(Motion.SHORT_MS))
                .transformedHeight(this, spec)
                .fillMaxWidth()
                .graphicsLayer {
                    val p = rise.value
                    translationY = (1f - p) * 24.dp.toPx()
                    alpha = p.coerceIn(dev.rmng.watch.wear.ui.motion.FAINTEST, 1f)
                }
                .cardHalo({ busy * (1f - ambient.dim) }, clock)
                .then(with(source) { Modifier.container() })
                .pinch(pinch.takeIf { pinched }, "open ${s.displayTitle}", press) { onOpen(source, surface, corner) },
            transformation = SurfaceTransformation(spec),
            shape = RoundedCornerShape(26.dp),
            contentPadding = PaddingValues(start = 18.dp, end = 20.dp, top = 10.dp, bottom = 10.dp),
            interactionSource = press,
        ) {
            if (pinch != null) PinchHint(pinch, tint = look.title) { SessionCardContent(s, look, dot, { eyebrow }, status, source) } else SessionCardContent(s, look, dot, { eyebrow }, status, source)
        }
    }
}

/** A session card's lines: its dot, agent and status, its title, and what it runs, asks or last said. */
@Composable
private fun SessionCardContent(s: AgentSession, look: CardLook, dot: DotState, eyebrow: () -> Color, status: String, source: ExpandSource) {
    Column(Modifier.fillMaxWidth()) {
        // The dot and the mark stand on the status's first line when it wraps.
        Row(verticalAlignment = Alignment.Top) {
            AnimatedStatusDot(dot, Modifier.padding(top = 2.dp), size = 12.dp)
            Spacer(Modifier.width(8.dp))
            AgentMark(s.agent, with(source) { Modifier.padding(top = 1.dp).part("agent") }, size = 14.dp)
            Spacer(Modifier.width(6.dp))
            TintedText(status, RmngType.LabelS, eyebrow, modifier = with(source) { Modifier.part("status") }, maxLines = 2)
        }
        Spacer(Modifier.height(4.dp))
        Text(s.displayTitle, style = RmngType.TitleM, color = look.title, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = with(source) { Modifier.part("title") })
        s.tool?.let { t ->
            Row(verticalAlignment = Alignment.Top, modifier = Modifier.padding(top = 2.dp)) {
                StatusGlyph(GlyphState.RUNNING, size = 14.dp, modifier = Modifier.padding(top = 1.dp))
                Spacer(Modifier.width(8.dp))
                Text(Format.toolLine(t), style = RmngType.Code, color = RmngColors.WorkTx, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        s.pending?.let { p ->
            Text(
                "Asks: " + p.tool + (p.input?.let { ": " + Format.clip(it, 60) } ?: ""),
                style = RmngType.LabelS,
                color = RmngColors.WaitTx,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        s.lastSaid?.takeIf { it.isNotBlank() && s.pending == null }?.let {
            Text(it, style = RmngType.LabelS, color = RmngColors.OnSurfaceVar, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
        }
        if (!s.canSend) {
            Text("Read only", style = RmngType.LabelS, color = RmngColors.OnSurfaceVar, modifier = Modifier.padding(top = 2.dp))
        }
    }
}

/**
 * The busy halo of a session card: the bezel halo's comet, small, running around the card's
 * outline once per [Motion.SWEEP_MS]. [strength] (0 to 1) fades it with the state.
 */
private fun Modifier.cardHalo(strength: () -> Float, clock: LiveClock): Modifier = drawWithContent {
    drawContent()
    val k = strength()
    if (k <= 0f) return@drawWithContent
    val w = 1.5.dp.toPx()
    val c = Offset(size.width / 2f, size.height / 2f)
    val angle = if (clock.animating) clock.loop(Motion.SWEEP_MS) * 360f else 0f
    val r = minOf(size.height / 2f, 26.dp.toPx())
    drawRoundRect(
        brush = RotatedSweep(angle - 90f, c),
        topLeft = Offset(w / 2f, w / 2f),
        size = Size(size.width - w, size.height - w),
        cornerRadius = CornerRadius(r - w / 2f),
        style = Stroke(width = w),
        alpha = k,
    )
}

/** The halo's gradient (BezelHalo's: dark, then blue, then a white head) turned [degrees] about [center]. */
private class RotatedSweep(private val degrees: Float, private val center: Offset) : ShaderBrush() {
    override fun createShader(size: Size): Shader {
        val shader = SweepGradientShader(
            center,
            listOf(RmngColors.Work.copy(alpha = 0f), RmngColors.Work.copy(alpha = 0f), RmngColors.Work.copy(alpha = 0.95f), RmngColors.WorkHi),
            listOf(0f, 0.55f, 0.94f, 1f),
        )
        shader.setLocalMatrix(android.graphics.Matrix().apply { setRotate(degrees, center.x, center.y) })
        return shader
    }
}
