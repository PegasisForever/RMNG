package dev.rmng.watch.wear.tile

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Text
import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.wear.AppGraph
import dev.rmng.watch.wear.DeepLink
import dev.rmng.watch.wear.core.Outbox
import dev.rmng.watch.wear.core.OwnAction
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.ui.LiveUpdateAsk
import dev.rmng.watch.wear.ui.OperatorBubble
import dev.rmng.watch.wear.ui.motion.GlyphState
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.ui.motion.HapticChoreographer
import dev.rmng.watch.wear.ui.motion.KeepTicking
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.PressHaptic
import dev.rmng.watch.wear.ui.motion.RollingNumber
import dev.rmng.watch.wear.ui.motion.StatusGlyph
import dev.rmng.watch.wear.ui.motion.arrival
import dev.rmng.watch.wear.ui.motion.currentLiveClock
import dev.rmng.watch.wear.ui.motion.rememberArrival
import dev.rmng.watch.wear.ui.motion.shake
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngTheme
import dev.rmng.watch.wear.ui.theme.RmngType
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * The tile's Continue: sends "continue" to the session of the clone in [DeepLink.EXTRA_CLONE_ID]
 * that waits for the operator's next prompt, after a countdown the operator can undo
 * ([QuickSender]). It opens that clone in the app instead when there is not exactly one such
 * session or a dialog is open ([QuickSend.target]). Swiping it away before the send also
 * cancels.
 *
 * It must be exported for the tile to start it, so it runs a Continue only for a launch that
 * carries the install's [ContinueKey]. A first launch without it opens the clone in the app, and
 * a later tap without it changes nothing.
 *
 * It is `singleTop`, so a later tap reaches this screen through [onNewIntent] when Android
 * brings its task back, and [QuickSendViewModel.begin] decides what the tap starts. A screen
 * that Android rebuilds after the app's process ended starts nothing from its old tap. An ended
 * Continue closes when the screen stops.
 *
 * While it is started it allows the Direct path's Wi-Fi request, as the app's main screen does.
 * A delivered send starts the clone's Live Update. The first one without the notification
 * permission asks for it ([LiveUpdateAsk]) before the screen closes.
 */
class QuickSendActivity : ComponentActivity() {
    internal val vm: QuickSendViewModel by viewModels {
        viewModelFactory { initializer { QuickSendViewModel(this@QuickSendActivity.graph) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val clone = cloneOf(intent)
        if (clone == null || !fromTile(intent)) {
            // Not the tile's tap, or one from a tile drawn without the key: the clone opens in
            // the app, where nothing sends without the operator.
            if (clone != null && savedInstanceState == null) startActivity(DeepLink.openClone(this, clone))
            finish()
            return
        }
        // After a configuration change the same Continue still runs. Rebuilt after the process
        // ended, the screen waits for a new tap (onNewIntent), and onResume closes it without one.
        if (savedInstanceState == null) vm.begin(clone)
        val graph = this.graph
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                graph.connection.resume()
                try {
                    awaitCancellation()
                } finally {
                    graph.connection.pause()
                }
            }
        }
        val haptics = HapticChoreographer(graph.haptics)
        setContent {
            RmngTheme(haptics) {
                val run by vm.run.collectAsStateWithLifecycle()
                // A new Continue starts the screen over: its stage, title and closing state.
                run?.let { r -> key(r) { QuickSendRunScreen(r, graph) } }
            }
        }
    }

    @Composable
    private fun QuickSendRunScreen(run: QuickRun, graph: AppGraph) {
        val stage by run.sender.stage.collectAsStateWithLifecycle()
        val title by run.title.collectAsStateWithLifecycle()
        // A first send without the notification permission asks for it before closing.
        // The screen closes on the answer, also one given in the app while it waits.
        var closing by remember { mutableStateOf(false) }
        QuickSendScreen(
            stage,
            title,
            onUndo = run.sender::undo,
            onRetry = run.sender::retry,
            onOpen = { openWaiting ->
                startActivity(DeepLink.openClone(this, run.sender.clone, openWaiting))
                finish()
            },
            onDone = { if (graph.liveUpdates.asking.value) closing = true else finish() },
        )
        LiveUpdateAsk(shown = closing, onAnswered = ::finish)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (fromTile(intent)) cloneOf(intent)?.let(vm::begin)
    }

    override fun onResume() {
        super.onResume()
        if (vm.run.value == null) finish()
    }

    override fun onStop() {
        super.onStop()
        // An ended Continue does not wait hidden for the next tap. While the notification
        // question is open it stays: it closes on the answer. A countdown keeps running.
        val ended = vm.run.value?.sender?.stage?.value?.ended ?: true
        if (!isChangingConfigurations && ended && !graph.liveUpdates.asking.value) finish()
    }

    private fun cloneOf(intent: Intent?): String? =
        intent?.getStringExtra(DeepLink.EXTRA_CLONE_ID)?.takeIf { it.isNotBlank() }

    /** Whether [intent] carries this install's [ContinueKey], which only the tile has. */
    private fun fromTile(intent: Intent): Boolean = ContinueKey.matches(this, intent.getStringExtra(ContinueKey.EXTRA))
}

/** One Continue on the screen: its sender and the clone's title. */
class QuickRun(val sender: QuickSender, val title: StateFlow<String>)

/** The screen's Continue, kept across a configuration change. Its scope ends with the activity. */
class QuickSendViewModel(private val graph: AppGraph, private val api: RmngApi = graph.api) : ViewModel() {
    private val _run = MutableStateFlow<QuickRun?>(null)

    /** The Continue on the screen, null until the first [begin]. */
    val run: StateFlow<QuickRun?> = _run

    /**
     * A tap on the tile's Continue for [clone]. While the same clone's Continue still runs, it
     * changes nothing. Otherwise a new Continue replaces the one on the screen
     * ([QuickSend.startsAnew]), which stops first if it has not sent yet.
     */
    fun begin(clone: String) {
        val current = _run.value?.sender
        if (!QuickSend.startsAnew(current, clone)) return
        current?.undo()
        val title = MutableStateFlow(clone)
        val sender = QuickSender(api, clone, viewModelScope) { at ->
            graph.liveUpdates.sent(clone, at)
            graph.fleetBeats.acted(clone, OwnAction.STARTS_RUN)
        }
        _run.value = QuickRun(sender, title)
        viewModelScope.launch { graph.summaryCache.load()?.clone(clone)?.displayTitle?.let { title.value = it } }
        sender.start()
    }
}

/** [QuickSendView] in the app's scaffold, without the time: the bezel holds the countdown ring. */
@Composable
fun QuickSendScreen(
    stage: QuickStage,
    cloneTitle: String,
    onUndo: () -> Unit,
    onRetry: () -> Unit,
    onOpen: (openWaiting: Boolean) -> Unit,
    onDone: () -> Unit,
) {
    AppScaffold(timeText = {}) { QuickSendView(stage, cloneTitle, onUndo, onRetry, onOpen, onDone) }
}

/**
 * The Continue screen: the clone's title, the reply as the operator's green bubble, and under
 * it what happens to it.
 *
 * - Finding: a small spinning arc, and an emerald comet runs round the bezel.
 * - Counting: "Sending in 3" with the digit rolling down each second (a tick each time), an
 *   emerald ring at the bezel that runs down with the time, and Undo as the edge button.
 * - Sending: the ring hands over to the comet.
 * - Sent: the ring closes round the screen on the bouncy spring, the check draws itself with
 *   the delivered haptic and the path it took, and the screen closes [SENT_HOLD_MS] later.
 * - Failed: the bubble shakes with a heavy click (a send that may have gone out only clicks),
 *   the reason shows, Retry when it is safe, and Open as the edge button.
 *
 * Reduced motion: the ring steps down once a second, the comet holds still, and the entrance
 * and the shake are fades or nothing.
 */
@Composable
fun QuickSendView(
    stage: QuickStage,
    cloneTitle: String,
    onUndo: () -> Unit,
    onRetry: () -> Unit,
    onOpen: (openWaiting: Boolean) -> Unit,
    onDone: () -> Unit,
) {
    val motion = LocalMotion.current
    val haptics = LocalHaptics.current
    val open by rememberUpdatedState(onOpen)
    val done by rememberUpdatedState(onDone)
    LaunchedEffect(stage) {
        when (stage) {
            is QuickStage.Open -> open(stage.openWaiting)
            is QuickStage.Sent -> {
                delay(SENT_HOLD_MS)
                done()
            }
            QuickStage.Undone -> {
                delay(Motion.SHORT_MS.toLong())
                done()
            }
            else -> Unit
        }
    }

    // What is left of the countdown, 1 to 0, read in the ring's draw phase. Undo runs it out fast.
    // It counts by the frame clock, not on a tween: "Remove animations" ends a tween on its first
    // frame, while the reply still waits the whole countdown.
    val left = remember { Animatable(1f) }
    // The ring closing round the screen once the reply is delivered.
    val closed = remember { Animatable(0f) }
    val counting = stage is QuickStage.Counting
    LaunchedEffect(stage::class) {
        when (stage) {
            is QuickStage.Counting -> {
                left.snapTo(1f)
                var start = -1L
                while (true) {
                    val now = withFrameMillis { it }
                    if (start < 0L) start = now
                    val gone = now - start
                    left.snapTo(1f - (gone.toFloat() / QuickSend.COUNTDOWN_MS).coerceAtMost(1f))
                    if (gone >= QuickSend.COUNTDOWN_MS) break
                }
            }
            QuickStage.Undone -> left.animateTo(0f, motion.exit(Motion.SHORT_MS))
            is QuickStage.Sent -> closed.animateTo(1f, motion.bouncy(visibilityThreshold = 0.001f))
            else -> Unit
        }
    }
    val seconds by remember { derivedStateOf { QuickSend.secondsLeft(left.value) } }
    LaunchedEffect(counting, seconds) {
        if (counting && seconds < (QuickSend.COUNTDOWN_MS / 1000).toInt()) haptics.play(Haptic.TICK)
    }

    Box(Modifier.fillMaxSize()) {
        CountdownRing(
            stage = stage,
            fraction = {
                when (stage) {
                    // Reduced motion: whole seconds only.
                    is QuickStage.Counting -> if (motion.reduced) seconds / (QuickSend.COUNTDOWN_MS / 1000f) else left.value
                    QuickStage.Undone -> left.value
                    is QuickStage.Sent -> closed.value
                    else -> 0f
                }
            },
        )
        val small = LocalConfiguration.current.screenHeightDp < SMALL_SCREEN_DP
        Column(
            Modifier
                .fillMaxSize()
                .padding(start = 8.dp, end = 8.dp, top = if (small) 14.dp else 20.dp, bottom = EDGE_ROOM),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val a0 = rememberArrival(enters = true, slot = 0)
            val a1 = rememberArrival(enters = true, slot = 1)
            val a2 = rememberArrival(enters = true, slot = 2)
            Text(
                cloneTitle,
                style = RmngType.LabelS,
                color = RmngColors.OnSurfaceVar,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = SIDE).arrival(a0, motion),
            )
            Spacer(Modifier.height(if (small) 6.dp else 8.dp))
            ReplyBubble(stage, Modifier.arrival(a1, motion))
            Spacer(Modifier.height(if (small) 6.dp else 10.dp))
            Column(Modifier.fillMaxWidth().arrival(a2, motion), horizontalAlignment = Alignment.CenterHorizontally) {
                StatusRow(stage, seconds, onRetry)
                Detail(stage, reasonLines = if (small) 1 else 2)
            }
        }
        StageEdgeButton(stage, onUndo, onOpen = { open(false) })
    }
}

/** The reply in the operator's green bubble: it gives a little when sent, and shakes on a failure. */
@Composable
private fun ReplyBubble(stage: QuickStage, modifier: Modifier) {
    val motion = LocalMotion.current
    val haptics = LocalHaptics.current
    val failed = stage as? QuickStage.Failed
    val hard = failed != null && !failed.failure.unsure
    val shake = remember { Animatable(1f) }
    val give = remember { Animatable(1f) }
    LaunchedEffect(failed) {
        if (failed == null) return@LaunchedEffect
        if (hard && !motion.reduced) {
            haptics.onFrame(Haptic.HEAVY)
            shake.snapTo(0f)
            shake.animateTo(1f, tween(Motion.SHAKE_MS, easing = LinearEasing))
        } else {
            haptics.play(Haptic.HEAVY)
        }
    }
    LaunchedEffect(stage is QuickStage.Sent) {
        if (stage is QuickStage.Sent && !motion.reduced) {
            give.snapTo(0.94f)
            give.animateTo(1f, motion.bouncy())
        }
    }
    OperatorBubble(
        QuickSend.TEXT,
        modifier = modifier
            .graphicsLayer {
                scaleX = give.value
                scaleY = give.value
                transformOrigin = TransformOrigin.Center
            }
            .shake { shake.value },
        failed = hard,
        maxLines = 1,
    )
}

/** What happens to the reply, with its glyph: the countdown, sending, the path it took, or why it failed. */
@Composable
private fun StatusRow(stage: QuickStage, seconds: Int, onRetry: () -> Unit) {
    val haptics = LocalHaptics.current
    val motion = LocalMotion.current
    val glyph = when (stage) {
        QuickStage.Finding, is QuickStage.Sending -> GlyphState.RUNNING
        is QuickStage.Sent -> GlyphState.DONE
        is QuickStage.Failed -> if (stage.failure.unsure) GlyphState.STILL else GlyphState.FAILED
        else -> null
    }
    val ink by animateColorAsState(
        when (stage) {
            is QuickStage.Sent, is QuickStage.Counting -> RmngColors.MineTx
            is QuickStage.Failed -> if (stage.failure.unsure) RmngColors.WaitTx else RmngColors.AttnTx
            else -> RmngColors.OnSurfaceVar
        },
        motion.timed(Motion.SHORT_MS),
        label = "status ink",
    )
    Row(
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        // Kept through the countdown, folded away, so the check always morphs from the arc
        // and plays the delivered haptic, even when the reply lands within a frame.
        val glyphShown by animateFloatAsState(if (glyph != null) 1f else 0f, motion.timed(Motion.SHORT_MS), label = "glyph")
        Box(
            Modifier
                .width(GLYPH_SLOT * glyphShown)
                .clipToBounds()
                .graphicsLayer { alpha = glyphShown }
                .then(if (glyph == null) Modifier.clearAndSetSemantics { } else Modifier),
        ) {
            StatusGlyph(
                glyph ?: GlyphState.RUNNING,
                size = 14.dp,
                runningColor = RmngColors.MineTx,
                doneColor = RmngColors.MineTx,
                stillColor = RmngColors.WaitTx,
                onMark = { if (stage is QuickStage.Sent) haptics.play(Haptic.CONFIRM) },
            )
        }
        when (stage) {
            is QuickStage.Counting -> {
                Text("Sending in ", style = RmngType.TitleM, color = ink, modifier = Modifier.clearAndSetSemantics { })
                RollingNumber(
                    seconds,
                    RmngType.count(RmngType.TitleM),
                    { ink },
                    description = "Sending in $seconds",
                )
            }
            else -> Text(statusText(stage), style = RmngType.TitleM, color = ink, maxLines = 1)
        }
        val failed = stage as? QuickStage.Failed
        if (failed != null && !failed.failure.unsure) {
            Spacer(Modifier.width(8.dp))
            RetryPill(onRetry)
        }
    }
}

private fun statusText(stage: QuickStage): String = when (stage) {
    QuickStage.Finding -> "Finding the session"
    is QuickStage.Sending -> "Sending"
    is QuickStage.Sent -> Outbox.label(stage.via).replaceFirstChar { it.uppercaseChar() }
    is QuickStage.Failed -> if (stage.failure.unsure) "Maybe sent" else "Not sent"
    QuickStage.Undone -> "Not sent"
    is QuickStage.Open -> "Opening the clone"
    is QuickStage.Counting -> "Sending"
}

/**
 * The session the reply goes to, or why it failed (`t-label-s`). An empty line holds its place
 * while there is neither, so the column does not jump when the session is found.
 */
@Composable
private fun Detail(stage: QuickStage, reasonLines: Int) {
    val text = when (stage) {
        is QuickStage.Counting -> "to ${stage.session.displayTitle}"
        is QuickStage.Sending -> "to ${stage.session.displayTitle}"
        is QuickStage.Sent -> "to ${stage.session.displayTitle}"
        is QuickStage.Failed -> stage.failure.reason
        else -> ""
    }
    Text(
        text,
        style = RmngType.LabelS,
        color = RmngColors.OnSurfaceVar,
        maxLines = if (stage is QuickStage.Failed) reasonLines else 1,
        overflow = TextOverflow.Ellipsis,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(top = 2.dp, start = SIDE, end = SIDE),
    )
}

@Composable
private fun RetryPill(onRetry: () -> Unit) {
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK)
    Text(
        "Retry",
        style = RmngType.LabelS.copy(fontWeight = FontWeight(650)),
        color = RmngColors.OnAttnDeep,
        maxLines = 1,
        modifier = Modifier
            .background(RmngColors.AttnDeep, RoundedCornerShape(50))
            .clickable(interactionSource = press, indication = null, onClick = onRetry)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    )
}

/** Undo while the reply can still be stopped, Open after a failure, nothing otherwise. */
@Composable
private fun BoxScope.StageEdgeButton(stage: QuickStage, onUndo: () -> Unit, onOpen: () -> Unit) {
    val motion = LocalMotion.current
    val label = when (stage) {
        QuickStage.Finding, is QuickStage.Counting -> "Undo"
        is QuickStage.Failed -> "Open"
        else -> null
    }
    // The last label stays while the button leaves.
    var shown by remember { mutableStateOf(label ?: "Undo") }
    if (label != null) shown = label
    AnimatedVisibility(
        visible = label != null,
        modifier = Modifier.align(Alignment.BottomCenter),
        enter = slideInVertically(motion.settle()) { it } + fadeIn(motion.enter(Motion.SHORT_MS)),
        exit = slideOutVertically(motion.exit()) { it } + fadeOut(motion.exit(Motion.SHORT_MS)),
    ) {
        val press = remember { MutableInteractionSource() }
        PressHaptic(press, Haptic.CLICK)
        EdgeButton(
            onClick = { if (shown == "Undo") onUndo() else onOpen() },
            buttonSize = EdgeButtonSize.ExtraSmall,
            interactionSource = press,
            colors = ButtonDefaults.buttonColors(containerColor = RmngColors.Surface, contentColor = RmngColors.OnSurface),
        ) {
            Text(shown, style = RmngType.LabelM)
        }
    }
}

/**
 * The bezel ring of the Continue screen, 6 dp at the edge over the `--track` circle. An
 * emerald arc from 12 o'clock, clockwise, [fraction] of the circle, with a `--mine-hi` head.
 * While the session is found or the reply is on its way, a comet with a gradient tail runs
 * round instead, once per [Motion.SWEEP_MS].
 */
@Composable
private fun CountdownRing(stage: QuickStage, fraction: () -> Float) {
    val motion = LocalMotion.current
    val clock = currentLiveClock()
    val travelling = stage == QuickStage.Finding || stage is QuickStage.Sending
    val comet by animateFloatAsState(if (travelling) 1f else 0f, motion.timed(Motion.MEDIUM_MS), label = "comet")
    val shown by animateFloatAsState(
        if (stage is QuickStage.Open || stage == QuickStage.Undone) 0f else 1f,
        motion.exit(Motion.SHORT_MS),
        label = "ring",
    )
    // Sent: the closed ring holds, then fades as the screen closes.
    val after by animateFloatAsState(
        if (stage is QuickStage.Sent) 0f else 1f,
        if (stage is QuickStage.Sent) motion.timed(Motion.LONG_MS, delayMs = (SENT_HOLD_MS - Motion.LONG_MS).toInt(), easing = Motion.EmphasizedAccelerate) else motion.timed(Motion.MICRO_MS),
        label = "ring after",
    )
    val moving by remember { derivedStateOf { comet > 0f } }
    KeepTicking(clock, moving)
    Canvas(Modifier.fillMaxSize().clearAndSetSemantics { }) {
        val w = RING.toPx()
        val c = Offset(size.width / 2f, size.height / 2f)
        val r = size.minDimension / 2f - w / 2f
        val a = shown * after
        if (a <= 0f) return@Canvas
        drawCircle(RmngColors.Track, radius = r, center = c, style = Stroke(width = w), alpha = a)
        val f = fraction().coerceIn(0f, 1f)
        if (f > 0f) {
            val sweep = 360f * f
            drawArc(
                RmngColors.Mine,
                startAngle = -90f,
                sweepAngle = sweep,
                useCenter = false,
                topLeft = Offset(c.x - r, c.y - r),
                size = Size(r * 2, r * 2),
                style = Stroke(width = w, cap = StrokeCap.Round),
                alpha = a,
            )
            if (f < 1f) {
                val head = Math.toRadians((sweep - 90f).toDouble())
                drawCircle(
                    RmngColors.MineHi,
                    radius = w * 0.42f,
                    center = Offset(c.x + r * kotlin.math.cos(head).toFloat(), c.y + r * kotlin.math.sin(head).toFloat()),
                    alpha = a,
                )
            }
        }
        if (comet > 0f) {
            val angle = clock.loop(Motion.SWEEP_MS) * 360f
            val clear = RmngColors.Mine.copy(alpha = 0f)
            val brush = Brush.sweepGradient(
                0f to clear,
                250f / 360f to clear,
                350f / 360f to RmngColors.Mine.copy(alpha = 0.9f),
                1f to RmngColors.MineHi,
                center = c,
            )
            rotate(angle - 90f, c) {
                drawCircle(brush, radius = r, center = c, style = Stroke(width = w), alpha = comet * a)
            }
        }
    }
}

/** How long the delivered state stays before the screen closes. */
const val SENT_HOLD_MS = 1_400L

private val RING = 6.dp

/** The status glyph and the gap after it. */
private val GLYPH_SLOT = 20.dp
private val SIDE = 22.dp

/** Room for the edge button (ExtraSmall, 46 dp) under the column. */
private val EDGE_ROOM = 50.dp

/** The 41 mm screen and smaller. */
private const val SMALL_SCREEN_DP = 200
