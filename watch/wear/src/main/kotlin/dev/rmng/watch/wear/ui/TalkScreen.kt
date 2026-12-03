package dev.rmng.watch.wear.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.composed
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.wear.core.FleetModel
import dev.rmng.watch.wear.core.Pinch
import dev.rmng.watch.wear.core.TalkPinch
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.talk.TalkCall
import dev.rmng.watch.wear.talk.TalkPhase
import dev.rmng.watch.wear.talk.TalkTarget
import dev.rmng.watch.wear.talk.TalkUi
import dev.rmng.watch.wear.talk.Turn
import dev.rmng.watch.wear.ui.motion.KeepTicking
import dev.rmng.watch.wear.ui.motion.collectAsHeldState
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.OrbMode
import dev.rmng.watch.wear.ui.motion.OrbTint
import dev.rmng.watch.wear.ui.motion.PressHaptic
import dev.rmng.watch.wear.ui.motion.VoiceOrb
import dev.rmng.watch.wear.ui.motion.ambientFill
import dev.rmng.watch.wear.ui.motion.currentLiveClock
import dev.rmng.watch.wear.ui.motion.hiddenInAmbient
import dev.rmng.watch.wear.ui.theme.AmbientInk
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngType

/** What the call screen's controls do. */
class TalkActions(
    val end: () -> Unit = {},
    /** A tap or double pinch while Gemini talks. */
    val interrupt: () -> Unit = {},
    /** Confirm on the card of the proposal with this id. */
    val confirm: (String) -> Unit = {},
    val cancel: () -> Unit = {},
    val undo: () -> Unit = {},
    val retry: () -> Unit = {},
)

/**
 * The call screen of [call], over its session's screen. Back, a swipe away from the session and
 * End all end the call. It tells the call whether it shows, resumed and not dimmed, which an
 * action needs (design 7.2, check 3).
 */
@Composable
fun TalkOverlay(call: TalkCall, session: AgentSession?) {
    val talk = LocalContext.current.graph.talk
    val ui by call.ui.collectAsHeldState()
    val ambient = LocalAmbient.current.active
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val shown = !ambient && lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    // Keyed on the call too: Retry's new call follows the old one's dispose, which cleared it.
    LaunchedEffect(call, shown) { talk.shown.value = shown }
    val activity = LocalActivity.current
    DisposableEffect(call) {
        onDispose {
            talk.shown.value = false
            // The session screen left (a swipe, or the deck moved on): the call ends with it.
            if (activity?.isChangingConfigurations != true && talk.call.value === call) talk.end()
        }
    }
    BackHandler { talk.end() }
    TalkView(
        ui = ui,
        session = session,
        level = call::level,
        actions = TalkActions(
            end = talk::end,
            interrupt = call::interrupt,
            confirm = call::confirm,
            cancel = call::cancelCard,
            undo = call::undo,
            retry = talk::retry,
        ),
    )
}

/**
 * The Talk call (design 9.2), full screen: the session's title and state dot at the top, the
 * orb in the middle, captions under it, and End at the bottom edge.
 *
 * - The orb is `--mine` while the operator talks, following the mic, and neutral grey while
 *   Gemini talks, following its voice. A thin ring around it says how the link stands: a blue
 *   sweep while it connects, amber while it reconnects or is slow, a still grey line when live.
 * - Captions: Gemini's words in `--on-surface`, the operator's in `--mine-tx`, what the
 *   operator is saying now at the end. The newest stay at the bottom, and the crown scrolls back.
 * - A proposal rises as a card from the bottom with its exact action, Cancel and Confirm.
 *   Confirm takes a tap or pinch only once the card is fully up and has shown for
 *   [TalkCall.CONFIRM_ARM_MS], so a touch aimed at End or at the card before cannot run it.
 *   During the countdown a ring fills around Confirm and Undo replaces Cancel.
 * - While Gemini talks and no card shows, a tap anywhere or a double pinch stops it and opens
 *   the mic.
 * - A call that did not start shows why, with Retry when another try may work.
 *
 * In ambient the orb is an outline, the captions grey, the card an outline without its buttons,
 * and End hides. Pure: screenshot tests drive it.
 */
@Composable
fun TalkView(
    ui: TalkUi,
    session: AgentSession?,
    level: () -> Float,
    actions: TalkActions,
    modifier: Modifier = Modifier,
) {
    val ambient = LocalAmbient.current
    val haptics = dev.rmng.watch.wear.ui.motion.LocalHaptics.current
    val clock = currentLiveClock()
    val failed = ui.phase == TalkPhase.FAILED
    val live = ui.phase == TalkPhase.LIVE || ui.phase == TalkPhase.RECONNECTING
    val modelTalks = ui.turn == Turn.MODEL
    val card = ui.card?.takeIf { live }
    val currentActions by rememberUpdatedState(actions)
    // The orb follows the level smoothly: smoothed where it is drawn, once a frame.
    val smoother = remember { Smoother() }
    val currentLevel by rememberUpdatedState(level)
    val drawnLevel: () -> Float = { smoother.next(currentLevel()) }

    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .graphicsLayer { }
            // Touches stop here: the session screen under the call takes none.
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
            .anyTap(live && modelTalks && card == null && !ambient.active) { currentActions.interrupt() },
    ) {
        val h = maxHeight
        val w = maxWidth
        Canvas(Modifier.fillMaxSize()) { drawRect(RmngColors.Bg) }

        val statusTop = h * STATUS_TOP
        TalkStatus(ui.target, session, Modifier.align(Alignment.TopCenter).padding(top = statusTop, start = w * STATUS_SIDE, end = w * STATUS_SIDE))

        // The orb and its link ring, just under the status line. A failed call's orb is grey
        // and smaller, and its ring hugs it, to leave room for why.
        val ring = if (failed) FAILED_RING else ORB_RADIUS + RING_GAP
        val orbCenter = statusTop + STATUS_LINE + ORB_CLEAR + ring
        val belowOrb = orbCenter + ring + BELOW_ORB
        Box(Modifier.fillMaxWidth().height(orbCenter * 2).align(Alignment.TopCenter)) {
            LinkRing(ui, ring, Modifier.fillMaxSize())
            VoiceOrb(
                level = drawnLevel,
                tint = if (modelTalks) OrbTint.GEMINI else OrbTint.SPEAK,
                mode = when {
                    failed -> OrbMode.MISSED
                    ui.phase == TalkPhase.LIVE -> OrbMode.LISTENING
                    else -> OrbMode.THINKING
                },
                radius = ORB_RADIUS,
                clock = clock,
                modifier = Modifier.fillMaxSize(),
            )
        }

        if (failed) {
            Failure(ui, actions, top = belowOrb, side = w * CAPTION_SIDE)
            return@BoxWithConstraints
        }

        Captions(
            ui = ui,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = belowOrb, start = w * CAPTION_SIDE, end = w * CAPTION_SIDE, bottom = END_CLEAR)
                .fillMaxSize(),
        )

        // The pinch: Confirm on a card, else interrupting Gemini.
        val pinchOn = LocalPinch.current.enabled
        val pinchTo = if (!pinchOn) TalkPinch.NONE else Pinch.talk(
            live = ui.phase == TalkPhase.LIVE,
            card = card != null,
            countdown = ui.countdown != null,
            confirming = ui.confirming,
            modelSpeaking = modelTalks,
        )
        val confirmSpot = rememberPinchSpot("talk.confirm")
        val interruptSpot = rememberPinchSpot("talk.interrupt")
        if (pinchTo == TalkPinch.INTERRUPT) {
            PinchAction(interruptSpot, "stop Gemini and talk") {
                haptics.play(Haptic.CLICK)
                actions.interrupt()
            }
        }

        val cardShown by animateFloatAsState(if (card != null) 1f else 0f, LocalMotion.current.settle(), label = "talk card")
        if (card == null && cardShown <= 0.01f) {
            EndButton(actions.end, Modifier.align(Alignment.BottomCenter))
        }
        if (card != null) {
            // Armed per proposal: a new card in the same spot starts over.
            var dwelt by remember(card.id) { mutableStateOf(false) }
            LaunchedEffect(card.id) {
                delay(TalkCall.CONFIRM_ARM_MS)
                dwelt = true
            }
            val armed = dwelt && cardShown >= 0.99f
            ProposalCard(
                text = card.card,
                armed = armed,
                onConfirm = { if (armed) actions.confirm(card.id) },
                tapOnly = card.tapOnly,
                countdown = ui.countdown,
                confirming = ui.confirming,
                actions = actions,
                pinch = confirmSpot.takeIf { pinchTo == TalkPinch.CONFIRM },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .graphicsLayer {
                        translationY = (1f - cardShown) * size.height
                        alpha = cardShown
                    },
            )
        }
    }
}

/** Exponential smoothing of the orb's level, one step per drawn frame. */
@Stable
private class Smoother {
    private var v = 0f
    fun next(x: Float): Float {
        v += (x.coerceIn(0f, 1f) - v) * 0.35f
        return v
    }
}

/** The session's state dot and title, one line. */
@Composable
private fun TalkStatus(target: TalkTarget, session: AgentSession?, modifier: Modifier) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        if (session != null) {
            SessionDotIcon(FleetModel.sessionDot(session), Modifier.size(8.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(
            session?.displayTitle ?: target.title,
            style = RmngType.LabelS,
            color = RmngColors.OnSurfaceVar,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** The link's state as a thin ring of [radius] around the orb. */
@Composable
private fun LinkRing(ui: TalkUi, radius: Dp, modifier: Modifier) {
    val ambient = LocalAmbient.current
    val clock = currentLiveClock()
    val moving = ui.phase != TalkPhase.LIVE && ui.phase != TalkPhase.FAILED || ui.slow
    KeepTicking(clock, moving && !ambient.active)
    val color = when {
        ui.phase == TalkPhase.FAILED -> RmngColors.Attn
        ui.phase == TalkPhase.RECONNECTING || ui.slow -> RmngColors.Wait
        ui.phase == TalkPhase.LIVE -> RmngColors.Idle
        else -> RmngColors.Work
    }
    Canvas(modifier) {
        val r = radius.toPx()
        val c = Offset(size.width / 2f, size.height / 2f)
        val line = (if (ambient.active) 1.dp else RING_WIDTH).toPx()
        if (!moving || ambient.active || !clock.animating) {
            drawCircle(color, radius = r, center = c, style = Stroke(line), alpha = if (ui.phase == TalkPhase.LIVE) 0.6f else 1f)
            return@Canvas
        }
        val start = clock.loop(Motion.SWEEP_MS) * 360f - 90f
        drawArc(
            color,
            startAngle = start,
            sweepAngle = 100f,
            useCenter = false,
            topLeft = Offset(c.x - r, c.y - r),
            size = Size(r * 2, r * 2),
            style = Stroke(line, cap = StrokeCap.Round),
        )
    }
}

/**
 * The captions, newest at the bottom: a list laid out from its end, so the crown scrolls back
 * to earlier lines. Gemini's words read `--on-surface`, the operator's `--mine-tx`. With no
 * words yet, the call's state.
 */
@Composable
private fun Captions(ui: TalkUi, modifier: Modifier) {
    val ambient = LocalAmbient.current.active
    val state = rememberLazyListState()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    // A new line brings the list back to its newest end.
    val newest = ui.captions.lastOrNull()?.let { it.id to it.text.length } to ui.interim
    LaunchedEffect(newest) { if (state.firstVisibleItemIndex <= 1) state.scrollToItem(0) }
    val note = when {
        ui.phase == TalkPhase.RECONNECTING -> "Reconnecting"
        ui.slow -> "Slow connection"
        else -> null
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        if (note != null) {
            Text(note, style = RmngType.LabelS, color = RmngColors.WaitTx, maxLines = 1)
            Spacer(Modifier.height(2.dp))
        }
        if (ui.captions.isEmpty() && ui.interim.isBlank()) {
            val text = when (ui.phase) {
                TalkPhase.STARTING -> "Getting ready"
                TalkPhase.CONNECTING -> "Connecting to Gemini"
                TalkPhase.RECONNECTING -> ""
                else -> "Listening"
            }
            Text(text, style = RmngType.BodyM, color = RmngColors.OnSurfaceVar, textAlign = TextAlign.Center, maxLines = 2)
            return@Column
        }
        LazyColumn(
            state = state,
            reverseLayout = true,
            contentPadding = PaddingValues(bottom = 2.dp),
            verticalArrangement = Arrangement.spacedBy(CAPTION_GAP),
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .topFade(CAPTION_FADE)
                .rotaryScrollable(RotaryScrollableDefaults.behavior(state), focus),
        ) {
            if (ui.interim.isNotBlank()) {
                item(key = "interim") { CaptionText(ui.interim, mine = true, ambient = ambient, interim = true) }
            }
            items(ui.captions.asReversed(), key = { it.id }) { c -> CaptionText(c.text, mine = c.mine, ambient = ambient) }
        }
    }
}

@Composable
private fun CaptionText(text: String, mine: Boolean, ambient: Boolean, interim: Boolean = false) {
    val color = when {
        ambient -> RmngColors.OnSurfaceVar
        mine -> RmngColors.MineTx
        else -> RmngColors.OnSurface
    }
    Text(
        text.trim(),
        style = RmngType.BodyM,
        color = if (interim && !ambient) color.copy(alpha = 0.75f) else color,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * Why the call did not start or broke off, from [top] down to the edge button: Try again when
 * another try may work, else Close. Back and a swipe close it too. The reason takes the lines
 * the screen has room for.
 */
@Composable
private fun Failure(ui: TalkUi, actions: TalkActions, top: Dp, side: Dp) {
    val f = ui.failure ?: return
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val room = maxHeight - top - END_CLEAR - FAILURE_TITLE
        val lines = (room / FAILURE_LINE).toInt().coerceIn(1, 3)
        Column(Modifier.align(Alignment.TopCenter).padding(top = top, start = side, end = side), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(f.title, style = RmngType.TitleS, color = RmngColors.OnSurface, textAlign = TextAlign.Center, maxLines = 2)
            f.detail?.let {
                Text(it, style = RmngType.BodyS, color = RmngColors.OnSurfaceVar, textAlign = TextAlign.Center, maxLines = lines, overflow = TextOverflow.Ellipsis)
            }
        }
        val retry = f.retry
        val press = remember { MutableInteractionSource() }
        PressHaptic(press, Haptic.CLICK)
        EdgeButton(
            onClick = if (retry) actions.retry else actions.end,
            modifier = Modifier.align(Alignment.BottomCenter).hiddenInAmbient(LocalAmbient.current),
            buttonSize = EdgeButtonSize.ExtraSmall,
            interactionSource = press,
            colors = if (retry) {
                ButtonDefaults.buttonColors(containerColor = RmngColors.Mine, contentColor = RmngColors.OnMine)
            } else {
                ButtonDefaults.buttonColors(containerColor = RmngColors.Surface, contentColor = RmngColors.OnSurface)
            },
        ) {
            Text(if (retry) "Try again" else "Close", style = RmngType.LabelM)
        }
    }
}

/** End: the red edge button. It hides in ambient, at the bezel. */
@Composable
private fun EndButton(onEnd: () -> Unit, modifier: Modifier) {
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK)
    Box(modifier.fillMaxWidth()) {
        EdgeButton(
            onClick = onEnd,
            modifier = Modifier.align(Alignment.BottomCenter).semantics { contentDescription = "End the call" }.hiddenInAmbient(LocalAmbient.current),
            buttonSize = EdgeButtonSize.ExtraSmall,
            interactionSource = press,
            colors = ButtonDefaults.buttonColors(containerColor = RmngColors.Attn, contentColor = RmngColors.OnAttnDeep),
        ) {
            Text("End", style = RmngType.LabelM)
        }
    }
}

/**
 * The proposal card: the exact action in `t-title-s`, then Cancel (Undo during the countdown)
 * and Confirm, which a ring fills around over the countdown. In ambient the card is an outline
 * and its buttons hide: nothing runs with the screen dimmed.
 */
@Composable
private fun ProposalCard(
    text: String,
    /** Confirm takes taps and pinches. */
    armed: Boolean,
    onConfirm: () -> Unit,
    tapOnly: Boolean,
    countdown: dev.rmng.watch.wear.talk.Countdown?,
    confirming: Boolean,
    actions: TalkActions,
    pinch: PinchSpot?,
    modifier: Modifier,
) {
    val ambient = LocalAmbient.current
    Box(
        modifier
            .fillMaxWidth()
            .ambientFill(RmngColors.SurfaceLow, RoundedCornerShape(topStart = CARD_CORNER, topEnd = CARD_CORNER), opaque = true),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 10.dp, start = 30.dp, end = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (tapOnly) {
                Text("Needs a tap", style = RmngType.LabelS, color = RmngColors.WaitTx, maxLines = 1)
            }
            Text(
                text,
                style = RmngType.TitleS,
                color = RmngColors.OnSurface,
                textAlign = TextAlign.Center,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { contentDescription = "Proposed: $text" },
            )
            Spacer(Modifier.height(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.hiddenInAmbient(ambient),
            ) {
                if (countdown != null) {
                    CallButton(null, "Undo", RmngColors.Surface, RmngColors.OnSurface, label = "Undo", onClick = actions.undo)
                } else {
                    CallButton(Icons.CloseLine, "Cancel", RmngColors.Surface, RmngColors.OnSurface, enabled = !confirming, onClick = actions.cancel)
                }
                Box(contentAlignment = Alignment.Center) {
                    if (countdown != null) CountdownRing(countdown)
                    PinchHaptics {
                        CallButton(
                            Icons.CheckLine,
                            "Confirm",
                            RmngColors.Mine,
                            RmngColors.OnMine,
                            enabled = countdown == null && !confirming && armed,
                            faded = confirming,
                            pinch = pinch,
                            onClick = onConfirm,
                        )
                    }
                }
            }
        }
    }
}

/** The countdown's ring around Confirm, filling in `--mine` over its time. */
@Composable
private fun CountdownRing(countdown: dev.rmng.watch.wear.talk.Countdown) {
    val fill = remember(countdown.proposalId, countdown.startedAtMs) { Animatable(0f) }
    LaunchedEffect(fill) { fill.animateTo(1f, tween(countdown.ms.toInt(), easing = LinearEasing)) }
    Canvas(Modifier.size(BUTTON + 10.dp)) {
        val line = 3.dp.toPx()
        val r = size.minDimension / 2f - line / 2f
        drawCircle(RmngColors.Track, radius = r, style = Stroke(line))
        drawArc(
            RmngColors.Mine,
            startAngle = -90f,
            sweepAngle = 360f * fill.value,
            useCenter = false,
            topLeft = Offset(size.width / 2f - r, size.height / 2f - r),
            size = Size(r * 2, r * 2),
            style = Stroke(line, cap = StrokeCap.Round),
        )
    }
}

/** A round button of the call screen, in its container color. A double pinch presses it while [pinch] is set. */
@Composable
private fun CallButton(
    icon: ImageVector?,
    description: String,
    container: Color,
    content: Color,
    enabled: Boolean = true,
    /** Shown faded: off for a reason the screen does not show otherwise. */
    faded: Boolean = !enabled,
    label: String? = null,
    pinch: PinchSpot? = null,
    onClick: () -> Unit,
) {
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK, enabled)
    val pressed by press.collectIsPressedAsState()
    val ink = if (LocalAmbient.current.active) AmbientInk.on(container, content) else content
    Box(
        Modifier
            .size(BUTTON)
            .graphicsLayer {
                val s = if (pressed) 0.92f else 1f
                scaleX = s
                scaleY = s
                alpha = if (faded) 0.45f else 1f
            }
            .ambientFill(container, CircleShape)
            .clickable(interactionSource = press, indication = null, enabled = enabled, onClick = onClick)
            .semantics { contentDescription = description }
            .pinch(pinch, description.lowercase(), press, onClick),
        contentAlignment = Alignment.Center,
    ) {
        val inner: @Composable () -> Unit = {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = ink, modifier = Modifier.size(24.dp))
            } else {
                Text(label.orEmpty(), style = RmngType.LabelM, color = ink)
            }
        }
        if (pinch != null) PinchHint(pinch, tint = ink) { inner() } else inner()
    }
}

/**
 * Talk's start from the session screen: asks for the microphone (and, once, for notifications,
 * so the call's notification with End shows) when it is missing, then calls [onStart]. Without
 * the microphone, [onRefused] says so.
 */
@Composable
fun rememberTalkStart(onStart: () -> Unit, onRefused: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val graph = context.graph
    val scope = rememberCoroutineScope()
    val start by rememberUpdatedState(onStart)
    val refused by rememberUpdatedState(onRefused)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true || has(context, Manifest.permission.RECORD_AUDIO)) start() else refused()
    }
    return remember(launcher) {
        {
            val askNotifications = !graph.prefs.value.talkAskedNotifications && !has(context, Manifest.permission.POST_NOTIFICATIONS)
            val missing = buildList {
                if (!has(context, Manifest.permission.RECORD_AUDIO)) add(Manifest.permission.RECORD_AUDIO)
                if (askNotifications) add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (missing.isEmpty()) {
                start()
            } else {
                if (askNotifications) scope.launch { graph.settings.setTalkAskedNotifications() }
                launcher.launch(missing.toTypedArray())
            }
        }
    }
}

private fun has(context: android.content.Context, permission: String) =
    context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

/** The status line's top: as on the session screen, 68 px of the 456 px face, and its height. */
private const val STATUS_TOP = 68f / 456f
private const val STATUS_SIDE = 0.16f
private val STATUS_LINE = 16.dp

/** The orb's radius at rest, and the room between the status line and its ring. */
private val ORB_RADIUS = 22.dp
private val ORB_CLEAR = 4.dp

/** The link ring: this far outside the orb, this wide. A failed call's ring, from the orb's center. */
private val RING_GAP = 7.dp
private val RING_WIDTH = 1.5.dp
private val FAILED_RING = 22.dp

/** The captions: from under the ring down to the End button, inside the round screen's sides. */
private val BELOW_ORB = 6.dp
private const val CAPTION_SIDE = 0.12f
private val CAPTION_GAP = 4.dp
private val CAPTION_FADE = 10.dp
/** The End edge button's height and its gap above the bezel. */
private val END_CLEAR = 50.dp

/** A failure's title line, and each line of its reason (`t-body-s`). */
private val FAILURE_TITLE = 18.dp
private val FAILURE_LINE = 14.dp

private val BUTTON = 48.dp
private val CARD_CORNER = 28.dp

/** Fades the top [height] of the content out, so a caption scrolling up leaves softly. */
private fun Modifier.topFade(height: Dp): Modifier = graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val f = (height.toPx() / size.height).coerceIn(0f, 1f)
        drawRect(
            androidx.compose.ui.graphics.Brush.verticalGradient(0f to Color.Transparent, f to Color.Black),
            blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
        )
    }

/**
 * Calls [onTap] for any tap on the call screen while [enabled], also one on a caption or a
 * button: it watches the touch before anything under it takes it, and consumes nothing. A drag
 * past the touch slop is a scroll, not a tap.
 */
private fun Modifier.anyTap(enabled: Boolean, onTap: () -> Unit): Modifier = composed {
    val tap by rememberUpdatedState(onTap)
    if (!enabled) Modifier else Modifier.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var moved = false
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) moved = true
                if (!change.pressed) {
                    if (!moved) tap()
                    break
                }
            }
        }
    }
}
