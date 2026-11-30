package dev.rmng.watch.wear.ui

import android.os.Build
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.center
import androidx.compose.ui.unit.toOffset
import androidx.wear.compose.foundation.LocalScreenIsActive
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.material3.onehandedgesture.OneHandedGestureAction
import androidx.wear.compose.material3.onehandedgesture.OneHandedGestureClickIndicator
import androidx.wear.compose.material3.onehandedgesture.OneHandedGestureClickIndicatorState
import androidx.wear.compose.material3.onehandedgesture.OneHandedGestureConfiguration
import androidx.wear.compose.material3.onehandedgesture.OneHandedGestureDefaults
import androidx.wear.compose.material3.onehandedgesture.OneHandedGestureIndicatorSize
import androidx.wear.compose.material3.onehandedgesture.OneHandedGesturePriority
import androidx.wear.compose.material3.onehandedgesture.OneHandedGestureScrollIndicator
import androidx.wear.compose.material3.onehandedgesture.OneHandedGestureScrollIndicatorState
import androidx.wear.compose.material3.onehandedgesture.oneHandedGesture
import androidx.wear.compose.material3.onehandedgesture.rememberOneHandedGestureConfiguration
import androidx.compose.animation.core.snap
import androidx.wear.compose.material3.ScrollIndicatorDefaults
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.hiddenInAmbient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The double pinch, Wear OS 7's primary gesture action (`core/Pinch.kt` picks its element on
 * each screen). [enabled] is false below API 37, and then nothing registers. Nothing registers
 * in ambient either: the dimmed screen shows no hint, so the operator cannot see what a pinch
 * would do. Tests turn it on with [record], which keeps what registers so they can read it and
 * pinch, since Robolectric dispatches no gestures.
 */
@Stable
class PinchGestures(val enabled: Boolean, internal val record: Boolean = false) {
    internal val registered = mutableStateListOf<PinchEntry>()

    /** What a pinch would do now, by its label: one entry at most while a screen is settled. */
    val labels: List<String> get() = registered.map { it.label }

    /** True when every registered element keeps the library's own haptic silent. */
    val quiet: Boolean get() = registered.all { it.quiet }

    /** Does what a pinch does now: the element's press and release, then its action. */
    fun pinch() = registered.single().fire()

    /** Plays the hint of what a pinch would do now, as the system asks for it. */
    fun hint() = registered.single().hint()

    companion object {
        val Off = PinchGestures(enabled = false)

        /** Wear OS 7, the first to dispatch the gestures to apps. */
        const val API = 37

        fun forThisWatch(): PinchGestures = PinchGestures(enabled = Build.VERSION.SDK_INT >= API)
    }
}

val LocalPinch = staticCompositionLocalOf { PinchGestures.Off }

/** One registration, as [PinchGestures] records it for tests. [fire] runs what the library runs. */
internal class PinchEntry(
    val label: String,
    val quiet: Boolean,
    private val scope: CoroutineScope,
    private val gesture: suspend () -> Unit,
    val hint: () -> Unit,
) {
    fun fire() {
        scope.launch { gesture() }
    }
}

/** Which hint an element shows. */
internal enum class PinchHintKind { CLICK, SCROLL }

/**
 * One element that can take the pinch: its configuration, whose gesture id names it to the
 * system (which paces its hints by it), and its hint. Remember it with [rememberPinchSpot].
 */
@Stable
class PinchSpot internal constructor(internal val config: OneHandedGestureConfiguration, private val scope: CoroutineScope) {
    internal val click = OneHandedGestureClickIndicatorState()
    internal val scroll = OneHandedGestureScrollIndicatorState()

    /** The hint composed for this element, set once [PinchHint] or [PinchScrollHint] runs. */
    internal var kind: PinchHintKind? = null

    /** True while the hint plays. */
    var hinting by mutableStateOf(false)
        private set

    private var playing: Job? = null

    /**
     * Plays the hint. With reduced motion it swaps in and out with no scale, fade or jiggle, and
     * only the drawing of the pinching hand moves.
     */
    internal fun hint(reduced: Boolean) {
        val shows = kind ?: return
        if (hinting) return
        playing = scope.launch(if (reduced) StillMotion else kotlin.coroutines.EmptyCoroutineContext) {
            hinting = true
            try {
                if (shows == PinchHintKind.SCROLL) scroll.showIndicator() else click.showIndicator()
            } finally {
                hinting = false
            }
        }
    }

    /** Ends a hint that plays: the library puts the element back at rest in the same frame. */
    internal fun stop() {
        playing?.cancel()
        playing = null
    }
}

/** Stops [spot]'s hint while the screen is dimmed, so nothing moves in ambient. */
@Composable
private fun StillInAmbient(spot: PinchSpot) {
    if (LocalAmbient.current.active) SideEffect { spot.stop() }
}

/** Finishes each animation of the hint in one frame. */
private object StillMotion : MotionDurationScale {
    override val scaleFactor: Float = 0f
}

/**
 * A [PinchSpot] named [id] (stable across releases: the system paces hints by it).
 * [priority]: Clickable for a button or card, Scrollable for a list. Its hint stops as the screen
 * dims, also when the element that showed it has left the dimmed screen.
 */
@Composable
fun rememberPinchSpot(id: String, priority: OneHandedGesturePriority = OneHandedGesturePriority.Clickable): PinchSpot {
    val config = rememberOneHandedGestureConfiguration(OneHandedGestureAction.Primary, gestureId = id, priority = priority)
    val scope = rememberCoroutineScope()
    val spot = remember(config, scope) { PinchSpot(config, scope) }
    StillInAmbient(spot)
    return spot
}

/**
 * Lets a double pinch press this element while [spot] is not null, the pinch is on, the screen
 * is active and not in ambient. The pinch presses and releases [press] at the element's center,
 * so the element ripples and plays its press haptic as a tap would, then runs [onPinch]. [label]
 * completes "Double-pinch gesture to", which TalkBack reads. Call it inside [PinchHaptics].
 */
@Composable
fun Modifier.pinch(spot: PinchSpot?, label: String, press: MutableInteractionSource? = null, onPinch: () -> Unit): Modifier {
    val gestures = LocalPinch.current
    val ambient = LocalAmbient.current
    if (spot == null || !gestures.enabled || !LocalScreenIsActive.current || ambient.active) return this
    val reduced = LocalMotion.current.reduced
    val action by rememberUpdatedState(onPinch)
    val center = remember { PressCenter() }
    // A pinch the system delivered as the wrist dropped neither presses the element nor acts.
    val run = remember<suspend () -> Unit>(ambient, press) {
        {
            if (!ambient.active) {
                press?.let { source ->
                    val p = PressInteraction.Press(center.at)
                    source.emit(p)
                    source.emit(PressInteraction.Release(p))
                }
                action()
            }
        }
    }
    val hint = remember(spot, reduced) { { spot.hint(reduced) } }
    if (gestures.record) {
        val quiet = LocalHapticFeedback.current === NoHaptic
        val scope = rememberCoroutineScope()
        DisposableEffect(gestures, spot, label, run) {
            val entry = PinchEntry(label, quiet, scope, run, hint)
            gestures.registered.add(entry)
            onDispose { gestures.registered.remove(entry) }
        }
    }
    return onPlaced { center.at = it.size.center.toOffset() }.oneHandedGesture(
        gestureConfiguration = spot.config,
        onGestureLabel = label,
        onGestureAvailable = hint,
        onGesture = run,
    )
}

/** Where a pinch presses its element: the center, as the gesture library would. */
private class PressCenter {
    var at: Offset = Offset.Zero
}

/**
 * Hosts an element that takes the pinch. The gesture library plays a long press haptic of its
 * own for each pinch, on top of the element's press haptic. Here it plays none, so a pinch
 * clicks once, and only with the Haptics setting on.
 */
@Composable
fun PinchHaptics(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalHapticFeedback provides NoHaptic, content = content)
}

private object NoHaptic : HapticFeedback {
    override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) = Unit
}

/**
 * A pinch with no element of its own, such as a scroll: [onPinch] runs while [spot] is not null.
 * The caller plays its haptic.
 */
@Composable
fun PinchAction(spot: PinchSpot?, label: String, onPinch: () -> Unit) {
    PinchHaptics { Box(Modifier.pinch(spot, label, onPinch = onPinch)) }
}

/**
 * [content] with the pinch's hint: while [spot]'s hint plays, a pinching hand stands in for the
 * content for a moment. [tint] is the content's own color, as Wear's design asks. In ambient
 * only [content] shows, at the same size: the hand's drawing leaves the dimmed screen, so its
 * animation cannot run there.
 */
@Composable
fun PinchHint(
    spot: PinchSpot,
    modifier: Modifier = Modifier,
    size: OneHandedGestureIndicatorSize = OneHandedGestureIndicatorSize.Medium,
    tint: Color = OneHandedGestureDefaults.indicatorTint,
    content: @Composable () -> Unit,
) {
    if (LocalAmbient.current.active) {
        Box(modifier) { content() }
        return
    }
    OneHandedGestureClickIndicator(spot.config, spot.click, modifier, size, tint, content)
    SideEffect { spot.kind = PinchHintKind.CLICK }
}

/**
 * The scroll hint of [spot] at 3 o'clock: the scroll bar of [state] with the pinching hand in a
 * bubble beside it. It shows only while the hint plays, as the screens that use it have no
 * scroll bar of their own. In ambient it hides with the other bezel controls.
 */
@Composable
fun BoxScope.PinchScrollHint(spot: PinchSpot, state: TransformingLazyColumnState) {
    val motion = LocalMotion.current
    val shown by animateFloatAsState(
        if (spot.hinting) 1f else 0f,
        if (spot.hinting) motion.enter(Motion.MICRO_MS) else motion.exit(Motion.SHORT_MS),
        label = "pinch scroll hint",
    )
    val ambient = LocalAmbient.current
    Box(Modifier.align(Alignment.CenterEnd).graphicsLayer { alpha = shown * (1f - ambient.dim) }) {
        // Hidden in ambient, it still follows the list: a tick moves it in one frame.
        OneHandedGestureScrollIndicator(
            spot.config,
            spot.scroll,
            state,
            positionAnimationSpec = if (motion.instant) snap() else ScrollIndicatorDefaults.PositionAnimationSpec,
        )
    }
    SideEffect { spot.kind = PinchHintKind.SCROLL }
}

/**
 * True when item [key] is in plain view: its middle between [PLAIN_VIEW_TOP] and
 * [PLAIN_VIEW_BOTTOM] of the screen. The round screen shows little of a card nearer its edge.
 */
internal fun TransformingLazyColumnState.inPlainView(key: Any): Boolean {
    val info = layoutInfo
    val item = info.visibleItems.firstOrNull { it.key == key } ?: return false
    val middle = item.offset + item.transformedHeight / 2f
    val h = info.viewportSize.height
    return middle >= h * PLAIN_VIEW_TOP && middle <= h * PLAIN_VIEW_BOTTOM
}

private const val PLAIN_VIEW_TOP = 0.15f
private const val PLAIN_VIEW_BOTTOM = 0.85f

/**
 * Brings item [index] to the middle of the screen, as a double pinch on a list does: in one
 * frame with reduced motion.
 */
internal suspend fun TransformingLazyColumnState.bringToMiddle(index: Int, reduced: Boolean) {
    if (reduced) scrollToItem(index) else animateScrollToItem(index)
}

/**
 * The scroll bar of a [androidx.wear.compose.material3.ScreenScaffold] whose list may take the
 * pinch ([spot] not null): it carries the scroll hint, and looks like [ListScrollIndicator] at
 * rest and in ambient, where it hides.
 */
@Composable
fun PinchListIndicator(spot: PinchSpot?, state: TransformingLazyColumnState) {
    if (spot == null) {
        ListScrollIndicator(state)
        return
    }
    OneHandedGestureScrollIndicator(
        spot.config,
        spot.scroll,
        state,
        modifier = Modifier.hiddenInAmbient(LocalAmbient.current),
        positionAnimationSpec = if (LocalMotion.current.instant) snap() else ScrollIndicatorDefaults.PositionAnimationSpec,
    )
    SideEffect { spot.kind = PinchHintKind.SCROLL }
}
