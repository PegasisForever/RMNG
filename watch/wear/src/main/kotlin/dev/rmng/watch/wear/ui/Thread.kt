package dev.rmng.watch.wear.ui

import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import dev.rmng.watch.wear.ui.motion.Equalizer
import dev.rmng.watch.wear.ui.motion.Haptic
import dev.rmng.watch.wear.ui.motion.PressHaptic
import dev.rmng.watch.wear.ui.theme.RmngType
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Density
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.SwipeAway
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import dev.rmng.watch.wear.io.Hearing
import dev.rmng.watch.wear.io.OrbRequest
import dev.rmng.watch.wear.io.Voice
import dev.rmng.watch.wear.ui.motion.Arrivals
import dev.rmng.watch.wear.ui.motion.FlightDeck
import dev.rmng.watch.wear.ui.motion.FlightStart
import dev.rmng.watch.wear.ui.theme.RmngColors

/**
 * The moving parts a live thread screen (a session, the host chat) keeps across
 * recompositions: the bubbles in the air, the orb's cover, which rows already played their
 * entrance, and where the Speak button is (a typed or system-dictated message flies from it).
 */
@Stable
class ThreadChrome {
    val deck = FlightDeck()
    val orb = OrbStage()
    val arrivals = Arrivals()
    /** The Speak button's pill on screen, in root coordinates. */
    var speakBounds: Rect? by mutableStateOf(null)

    /** True once the open orb heard its words: the Speak button comes back as the orb clears. */
    var orbSent: Boolean by mutableStateOf(false)

    /** Flies [text] as the bubble of [key] from the Speak button: for text that did not come from the orb. */
    fun fromSpeak(key: String?, text: String) {
        if (key == null) return
        val b = speakBounds ?: return
        deck.launch(key, text, FlightStart.Chip(b, RmngColors.Mine, b.height / 2f))
    }
}

@Composable
fun rememberThreadChrome(): ThreadChrome = remember { ThreadChrome() }

/**
 * The voice orb's inputs: from [Voice] in the app, from fakes in screenshot tests. [level] is the
 * raw voice level (0 to 1), read only by the orb, which smooths it.
 */
class VoiceUi(
    val request: OrbRequest? = null,
    val hearing: Hearing = Hearing.Idle,
    val level: () -> Float = { 0f },
    val speak: (now: Boolean, from: Rect?) -> Unit = { _, _ -> },
    val start: () -> Unit = {},
    val finish: () -> Unit = {},
    val keyboard: (now: Boolean) -> Unit = {},
    val cancel: () -> Unit = {},
    val closed: () -> Unit = {},
)

/**
 * The orb inputs of a live [Voice]. The voice level is passed as a getter, so the level changing
 * many times a second redraws the orb without recomposing the screen.
 */
fun Voice.ui(): VoiceUi = VoiceUi(
    request = orb,
    hearing = capture.hearing,
    level = { capture.level },
    speak = { now, from -> speak(now, from) },
    start = capture::start,
    finish = capture::finish,
    keyboard = { now -> type(now) },
    cancel = capture::cancel,
    closed = ::close,
)

/**
 * Scrolls to the end of the list: animated when the end is near (a row or two arrived), a
 * jump when it is far. The item of [keepTop], when it is on screen and too tall to show
 * whole with the end, keeps its top at the top of the list's content instead: its top less
 * [inset] px, the room it leaves over its content.
 */
suspend fun TransformingLazyColumnState.scrollToEnd(animated: Boolean, keepTop: Any? = null, inset: Int = 0) {
    val info = layoutInfo
    val n = info.totalItemsCount
    if (n == 0) return
    val limit = info.viewportSize.height - info.afterContentPadding
    val last = info.visibleItems.lastOrNull()
    val held = keepTop?.let { k -> info.visibleItems.firstOrNull { it.key == k } }
    if (held != null && last != null && last.index == n - 1) {
        val toEnd = (last.offset + last.measuredHeight - limit).toFloat()
        val toTop = (held.offset + inset - info.beforeContentPadding).toFloat()
        if (toTop < toEnd) {
            if (toTop != 0f) {
                if (animated) animateScrollBy(toTop, androidx.compose.animation.core.spring(0.85f, 380f)) else scroll { scrollBy(toTop) }
            }
            return
        }
    }
    if (!animated || last == null || last.index < n - 3) {
        scrollToItem(n - 1)
        scroll { scrollBy(END_PUSH) }
        return
    }
    // The rows past the last visible one are not measured yet: guess, then settle the rest.
    val missing = (n - 1 - last.index) * GUESS_ROW_PX
    val distance = (last.offset + last.measuredHeight + missing - limit).toFloat()
    if (distance > 0f) animateScrollBy(distance, androidx.compose.animation.core.spring(0.85f, 380f))
    scroll { scrollBy(END_PUSH) }
}

private const val END_PUSH = 100_000f
private const val GUESS_ROW_PX = 60

/**
 * Fades the thread out under the fixed status line and above the bottom controls, so rows
 * dissolve into the black there instead of running under the text and buttons. Session.dc.html:
 * rows that scroll up fade over 4 dp to [top]; rows below [bottom] (from the bottom edge) fade
 * over 8 dp, down to [below] (0 to 1, read at draw time): 0 hides them, 1 shows them, for
 * when the controls there have gone.
 */
fun Modifier.threadFade(top: Dp, bottom: Dp, below: () -> Float = { 0f }): Modifier = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val h = size.height
        if (h <= 0f) return@drawWithContent
        val t0 = top.toPx() / h
        val t1 = (top.toPx() + TOP_FADE.toPx()) / h
        val b1 = (h - bottom.toPx() + BOTTOM_FADE.toPx()) / h
        val b0 = (h - bottom.toPx()) / h
        val clear = RmngColors.Bg.copy(alpha = 0f)
        val under = RmngColors.Bg.copy(alpha = below().coerceIn(0f, 1f))
        drawRect(
            Brush.verticalGradient(
                0f to clear,
                t0.coerceIn(0f, 1f) to clear,
                t1.coerceIn(0f, 1f) to RmngColors.Bg,
                b0.coerceIn(0f, 1f) to RmngColors.Bg,
                b1.coerceIn(0f, 1f) to under,
                1f to under,
            ),
            blendMode = BlendMode.DstIn,
        )
    }

private val TOP_FADE = 4.dp
private val BOTTOM_FADE = 8.dp

/**
 * Calls [onTap] for a tap that nothing under it took (DESIGN.md: tap anywhere to stop reading
 * aloud). Buttons and chips keep their own taps, and scrolls are not taps.
 */
fun Modifier.tapAnywhere(enabled: Boolean, onTap: () -> Unit): Modifier = composed {
    val tap by rememberUpdatedState(onTap)
    if (!enabled) Modifier else Modifier.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Final)
            val up = waitForUpOrCancellation(PointerEventPass.Final) ?: return@awaitEachGesture
            if (!up.isConsumed && (up.position - down.position).getDistance() < viewConfiguration.touchSlop) tap()
        }
    }
}

/** The round side buttons beside Speak (Session.dc.html: 52 dp, Wear's default icon button). */
val SIDE_BUTTON = 52.dp

/** The smallest touch area of a control: Material's 48 dp. */
val SIDE_TOUCH = 48.dp
val MIN_TOUCH = 48.dp

/** How far the "N new" pill's touch area reaches past its drawn 20 dp, on each side. */
private val PILL_TOUCH_INSET = 14.dp

/**
 * Where Speak and its side buttons sit on a round screen [w] by [h] px (Session.dc.html):
 *
 * - [pill]: the ExtraSmall edge button as `EdgeButton.kt` (`EdgeButtonShape`) draws it, 46 dp
 *   tall and 3 dp off the bottom, its width set by the screen's curve.
 * - [left] and [right]: the side buttons' centers, 8 dp inside the bezel and 6 dp clear of the
 *   pill's 17 dp top corners. On the 228 dp screen that is (46, 156) and (182, 156).
 * - [transcriptBottom]: where a thread above them ends, 8 dp over the side buttons' tops.
 */
class SpeakGeometry(val pill: Rect, val left: Offset, val right: Offset, val side: Float, val transcriptBottom: Float) {
    companion object {
        fun of(w: Float, h: Float, density: Density): SpeakGeometry = with(density) {
            val half = w / 2f
            val pad = 3.dp.toPx()
            val height = 46.dp.toPx()
            val ellipse = 58.dp.toPx()
            // The drawn pill's half width: the square root of half the ellipse's height times
            // the radius less the bottom padding (113.5 dp wide on the 228 dp screen).
            val pillHalf = sqrt(ellipse / 2f * (half - pad))
            val top = h - pad - height
            val pill = Rect(half - pillHalf, top, half + pillHalf, top + height)
            val corner = height - ellipse / 2f
            val side = SIDE_BUTTON.toPx()
            val r = minOf(w, h) / 2f
            val rho = r - 8.dp.toPx() - side / 2f
            // The pill's left top corner circle, from the screen's center.
            val a = half - (pill.left + corner)
            val b = pill.top + corner - h / 2f
            val d = side / 2f + corner + 6.dp.toPx()
            val c = sqrt(a * a + b * b)
            val k = (rho * rho + c * c - d * d) / 2f
            val phi = atan2(b, a) - acos((k / (rho * c)).coerceIn(-1f, 1f))
            val dx = rho * cos(phi)
            val dy = rho * sin(phi)
            val left = Offset(half - dx, h / 2f + dy)
            val right = Offset(half + dx, h / 2f + dy)
            SpeakGeometry(pill, left, right, side, left.y - side / 2f - 8.dp.toPx())
        }
    }
}

/**
 * Speak as the green edge button (`--mine`: the operator's own message), always one tap away,
 * with a side button on each shoulder (Session.dc.html). [shown] (0 to 1, read at draw time)
 * lowers the bar out of the way. The button hides while the orb it grew into is open.
 */
@Composable
fun BoxScope.SpeakBar(
    screen: BoxWithConstraintsScope,
    shown: () -> Float,
    enabled: Boolean,
    orbOpen: Boolean,
    chrome: ThreadChrome,
    onSpeak: (from: Rect?) -> Unit,
    left: (@Composable (Modifier) -> Unit)?,
    right: (@Composable (Modifier) -> Unit)?,
    label: String = "Speak",
) {
    val density = LocalDensity.current
    val w = with(density) { screen.maxWidth.toPx() }
    val h = with(density) { screen.maxHeight.toPx() }
    val geometry = remember(w, h, density) { SpeakGeometry.of(w, h, density) }
    if (!orbOpen) chrome.orbSent = false
    val lift = Modifier.graphicsLayer {
        val b = shown()
        translationY = (1f - b) * 24.dp.toPx()
        alpha = b
    }
    // [shown] changes every frame while the bar moves: composition reads only whether it is up.
    val currentShown by rememberUpdatedState(shown)
    val up by remember { derivedStateOf { currentShown() > 0.01f } }
    if (!up) return
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK, enabled)
    val measurer = rememberTextMeasurer()
    val withMic = remember(label, geometry, measurer) {
        with(density) {
            // The content window: the pill less its 17 dp top corners on each side.
            val room = geometry.pill.width - 2 * 17.dp.toPx()
            measurer.measure(label, SpeakLabel, maxLines = 1).size.width + 32.dp.toPx() <= room
        }
    }
    EdgeButton(
        onClick = { onSpeak(chrome.speakBounds) },
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .onGloballyPositioned {
                // The button's box spans the screen. Its pill is the part the shape draws.
                val root = it.boundsInRoot()
                val dx = root.left - it.boundsInParent().left
                val dy = root.top - it.boundsInParent().top
                chrome.speakBounds = geometry.pill.translate(dx, dy)
            }
            .then(lift)
            .graphicsLayer {
                // Hidden while the orb it grew into is up. After a send the orb is gone, so it
                // comes back as the orb's screen clears; after Cancel the orb shrinks back into it.
                alpha = when {
                    !orbOpen -> 1f
                    chrome.orbSent -> 1f - chrome.orb.open.value.coerceIn(0f, 1f)
                    else -> 0f
                }
            },
        buttonSize = EdgeButtonSize.ExtraSmall,
        enabled = enabled,
        interactionSource = press,
        colors = ButtonDefaults.buttonColors(
            containerColor = RmngColors.Mine,
            contentColor = RmngColors.OnMine,
            iconColor = RmngColors.OnMine,
            // Disabled is neutral: OnSurface at 38% on Surface still reads as "Speak" (3:1).
            disabledContainerColor = RmngColors.Surface,
            disabledContentColor = RmngColors.OnSurface.copy(alpha = 0.38f),
            disabledIconColor = RmngColors.OnSurface.copy(alpha = 0.38f),
        ),
    ) {
        // The mic goes where the pill is too narrow for both: the label never shrinks.
        if (withMic) {
            Icon(Icons.MicLine, contentDescription = null, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(8.dp))
        }
        // Centered on the mic, as Session.dc.html sets the label in a 24 dp line.
        Text(label, style = SpeakLabel, maxLines = 1, modifier = Modifier.align(Alignment.CenterVertically))
    }
    val half = geometry.side / 2f
    left?.invoke(Modifier.offset { IntOffset((geometry.left.x - half).roundToInt(), (geometry.left.y - half).roundToInt()) }.then(lift))
    right?.invoke(Modifier.offset { IntOffset((geometry.right.x - half).roundToInt(), (geometry.right.y - half).roundToInt()) }.then(lift))
}

/** Speak's label: `t-label-m` at 650. */
private val SpeakLabel = RmngType.LabelM.copy(fontWeight = FontWeight(650))

/** Read aloud (`--surface`, the speaker in `--on-surface`), and while reading, the moving equalizer: a tap stops it. */
@Composable
fun ReadAloudButton(speaking: Boolean, onRead: () -> Unit, modifier: Modifier) {
    SideButton(
        if (speaking) "Stop reading" else "Read aloud",
        RmngColors.Surface,
        onClick = { onRead() },
        size = SIDE_BUTTON,
        touch = SIDE_BUTTON,
        modifier = modifier,
    ) {
        if (speaking) {
            Equalizer(true, color = RmngColors.WorkTx, size = 22.dp)
        } else {
            Icon(Icons.SpeakerLine, contentDescription = null, tint = RmngColors.OnSurface, modifier = Modifier.size(22.dp))
        }
    }
}

/**
 * Keeps a live thread at its newest row (DESIGN.md, live transcript): new rows scroll into
 * view unless the operator scrolled up to read, and then [unseen] counts them for the
 * "N new" pill. The app's own scrolls do not count as the operator's.
 */
@Stable
class ThreadFollow internal constructor(val state: TransformingLazyColumnState, private val reduced: Boolean) {
    var stick by mutableStateOf(true)
        private set
    var unseen by mutableIntStateOf(0)
        private set
    internal var first by mutableStateOf(true)
    private var auto = false

    /** The key of a row the end of the list never scrolls past the top of, and its inset (see [scrollToEnd]). */
    internal var keepTop: Any? = null
    internal var keepTopInset: Int = 0
    private val seen = HashSet<String>()

    internal suspend fun watch() {
        snapshotFlow { state.isScrollInProgress to state.canScrollForward }.collect { (scrolling, more) ->
            if (!more) {
                stick = true
                unseen = 0
            } else if (scrolling && !auto) {
                stick = false
            }
        }
    }

    internal suspend fun arrived(keys: List<String>) {
        if (keys.isEmpty()) return
        val added = keys.count { it !in seen }
        keys.toCollection(seen)
        when {
            first -> {
                first = false
                // The list may not have laid out yet: the end is known after its first layout.
                snapshotFlow { state.layoutInfo.totalItemsCount }.first { it > 0 }
                ownScroll { state.scrollToEnd(animated = false) }
            }
            stick -> ownScroll { state.scrollToEnd(animated = !reduced, keepTop, keepTopInset) }
            else -> unseen += added
        }
    }

    /** Goes to the newest row and follows again: after a send, or a tap on the pill. */
    suspend fun toEnd() {
        stick = true
        ownScroll { state.scrollToEnd(animated = !reduced, keepTop, keepTopInset) }
    }

    /** Runs [block], a scroll of the app's own: it does not count as the operator scrolling away. */
    suspend fun own(block: suspend () -> Unit) = ownScroll(block)

    private suspend fun ownScroll(block: suspend () -> Unit) {
        auto = true
        try {
            block()
        } finally {
            auto = false
        }
    }
}

/**
 * A [ThreadFollow] for a list of [itemCount] items whose rows have [keys]. [change] is
 * whatever moves the end of the list (the last key, an extra row): the list follows it.
 * [keepTop] is a row whose top stays in view when it is too tall to show whole at the end,
 * less the [keepTopInset] of empty room over its content.
 */
@Composable
fun rememberThreadFollow(
    state: TransformingLazyColumnState,
    keys: List<String>,
    itemCount: Int,
    change: Any?,
    keepTop: Any? = null,
    keepTopInset: Dp = 0.dp,
    onSettled: () -> Unit = {},
): ThreadFollow {
    val motion = LocalMotion.current
    val follow = remember(state) { ThreadFollow(state, motion.reduced) }
    follow.keepTop = keepTop
    follow.keepTopInset = with(LocalDensity.current) { keepTopInset.roundToPx() }
    LaunchedEffect(follow) { follow.watch() }
    // The first rows open at the end of the thread, laid out there on their first frame.
    if (follow.first && keys.isNotEmpty()) SideEffect { state.requestScrollToItem(itemCount - 1) }
    LaunchedEffect(change) {
        follow.arrived(keys)
        onSettled()
    }
    return follow
}

/**
 * "N new" over the bottom controls while the operator reads further up. [bottom] is where the
 * drawn pill's bottom sits: its touch area reaches a little below that.
 */
@Composable
fun BoxScope.UnseenPill(follow: ThreadFollow, bottom: Dp) {
    val motion = LocalMotion.current
    val scope = rememberCoroutineScope()
    AnimatedVisibility(
        visible = follow.unseen > 0 && !follow.stick,
        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = (bottom - PILL_TOUCH_INSET).coerceAtLeast(0.dp)),
        enter = slideInVertically(motion.settle()) { it } + fadeIn(motion.enter(Motion.SHORT_MS)),
        exit = slideOutVertically(motion.exit()) { it / 2 } + fadeOut(motion.exit(Motion.SHORT_MS)),
    ) {
        NewPill(follow.unseen.coerceAtLeast(1), onClick = { scope.launch { follow.toEnd() } })
    }
}

/**
 * The voice orb over a thread screen, when [voice] has it open. What it hears goes to [onHeard]
 * with the orb's bounds, for the bubble's flight.
 */
@Composable
fun ThreadOrb(voice: VoiceUi, title: String, chrome: ThreadChrome, onHeard: (text: String, now: Boolean, orb: Rect) -> Unit) {
    val request = voice.request
    if (request == null) {
        // However the orb closed, the screen under it is whole again. Cancel and a heard result
        // animate it back first. A swipe, a pause and the keyboard close the orb without that.
        LaunchedEffect(Unit) { chrome.orb.open.snapTo(0f) }
        return
    }
    // Leaving the app stops the microphone: the orb closes.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        voice.cancel()
        voice.closed()
    }
    key(request) {
        SwipeAway(enabled = true, onDismiss = {
            voice.cancel()
            voice.closed()
        }) {
            VoiceOverlay(
                request = request,
                title = title,
                hearing = voice.hearing,
                level = voice.level,
                stage = chrome.orb,
                onStart = voice.start,
                onFinish = voice.finish,
                onRetry = voice.start,
                onKeyboard = { voice.keyboard(request.now) },
                onCancel = voice.cancel,
                onHeard = { text, orb ->
                    chrome.orbSent = true
                    onHeard(text, request.now, orb)
                },
                onClosed = voice.closed,
            )
        }
    }
}
