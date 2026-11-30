package dev.rmng.watch.wear.ui

import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ScrollFeedbackProvider
import android.view.View
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.RotaryInputModifierNode
import androidx.compose.ui.input.rotary.RotaryScrollEvent
import androidx.compose.ui.input.rotary.onPreRotaryScrollEvent
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.rotary.RotaryScrollableBehavior
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/** The Haptics setting, for the crown's haptics in lists. [dev.rmng.watch.wear.ui.theme.RmngTheme] provides it. */
val LocalCrownTicks = compositionLocalOf { true }

/**
 * The crown behavior of a list: the library's free glide, a spring that keeps its speed from
 * one detent to the next and then a fling, with the system crown ticks when [systemTicks].
 *
 * The library builds a new behavior on every call (compose-foundation 1.7.2,
 * RotaryScrollable.kt:304), and the list's rotary node compares behaviors by reference. A list
 * whose call site re-runs mid-turn would swap in the new one, and its first event restarts the
 * gesture, dropping the distance still in flight. So the first instance is kept. That is safe
 * because the library remembers its parts: the haptic handler and the fling behavior.
 *
 * Never wrap the result in another RotaryScrollableBehavior. The node gives nested scroll,
 * overscroll and the scroll direction only to the library's own class
 * (RotaryScrollable.kt:1813-1819), so a wrapped behavior turns the list backwards.
 */
@Composable
fun rememberCrownBehavior(state: TransformingLazyColumnState, systemTicks: Boolean = LocalCrownTicks.current): RotaryScrollableBehavior {
    val fresh = RotaryScrollableDefaults.behavior(state, hapticFeedbackEnabled = systemTicks)
    return remember(state, systemTicks) { fresh }
}

/**
 * The operator's hands on one list: the crown turning, a finger on the screen. [crownInput]
 * feeds it from the list's modifier and takes nothing from either input.
 *
 * It reads no clock and nothing in composition: crown events carry their own time, and [run]
 * waits with `delay` on its coroutine's dispatcher, which the Compose test's main clock also
 * drives.
 */
@Stable
class CrownInput {
    /**
     * True from a crown event until [QUIET_MS] pass with no event and no scroll [run] counts as
     * the crown's, so the library's fling after a fast turn still counts as the crown. A finger
     * down clears it.
     */
    var turning by mutableStateOf(false)
        private set

    /** True while a finger is down on the list. */
    var pressed by mutableStateOf(false)
        private set

    /** True when the last input was the crown, false after a finger down. */
    var fromCrown = false
        private set

    /** The last crown event: its px (positive toward the end of the list), its uptime and its device. */
    var lastPixels = 0f
        private set
    var lastMillis = -1L
        private set
    var deviceId = -1
        private set

    private val events = Channel<Unit>(Channel.CONFLATED)

    internal fun onCrown(event: RotaryScrollEvent) {
        lastPixels = event.verticalScrollPixels
        lastMillis = event.uptimeMillis
        deviceId = event.inputDeviceId
        fromCrown = true
        turning = true
        events.trySend(Unit)
    }

    internal fun onPointer(down: Boolean) {
        if (down && !pressed) {
            fromCrown = false
            turning = false
        }
        pressed = down
    }

    /**
     * Clears [turning] once the crown rests. [scrolling] is true while a scroll runs that counts
     * as the crown's, such as its fling. Run it for as long as the list is composed.
     */
    suspend fun run(scrolling: () -> Boolean) {
        events.receiveAsFlow().collectLatest {
            delay(QUIET_MS)
            snapshotFlow(scrolling).first { !it }
            turning = false
        }
    }
}

/**
 * Feeds [input] the crown events and touches that reach this list. Put it in the list's own
 * modifier: that runs before the list's crown handling, which then gets every event.
 */
fun Modifier.crownInput(input: CrownInput): Modifier = this
    .onPreRotaryScrollEvent {
        input.onCrown(it)
        false
    }
    .pointerInput(input) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                input.onPointer(event.changes.any { it.pressed })
            }
        }
    }

/** How long the operator's hands must rest before the app moves a list on its own. */
const val QUIET_MS = 300L

/**
 * A [CrownInput] for [state]'s list, with its [CrownInput.run] launched. Every scroll of the
 * list counts as the crown's, the app's own too. So on a card list, a double pinch's bring that
 * starts within [QUIET_MS] of a crown event, or during its fling, ticks as cards pass. A
 * transcript leaves its own scrolls out ([ThreadFollow]).
 */
@Composable
fun rememberCrownInput(state: TransformingLazyColumnState): CrownInput {
    val input = remember { CrownInput() }
    LaunchedEffect(input, state) { input.run { state.isScrollInProgress } }
    return input
}

/**
 * The crown haptics a list plays itself: [item] as an item passes the middle of the screen,
 * [limit] when the crown pushes into an end. [RmngTheme][dev.rmng.watch.wear.ui.theme.RmngTheme]
 * provides it as [LocalCrownFeedback].
 */
interface CrownFeedback {
    fun item(deviceId: Int)

    fun limit(deviceId: Int, atStart: Boolean)

    companion object {
        /** Plays nothing: previews, screenshots, and before API 36. */
        val Silent: CrownFeedback = object : CrownFeedback {
            override fun item(deviceId: Int) = Unit

            override fun limit(deviceId: Int, atStart: Boolean) = Unit
        }

        /** The system's crown haptics through [view] from API 36, else [Silent]. */
        fun platform(view: View): CrownFeedback =
            if (Build.VERSION.SDK_INT >= ITEM_TICKS_API) PlatformCrownFeedback(view) else Silent
    }
}

/**
 * The system's own rotary haptics, the ones the library plays from API 36 (compose-foundation
 * 1.7.2, Haptics.kt:300-345).
 */
@RequiresApi(ITEM_TICKS_API)
private class PlatformCrownFeedback(view: View) : CrownFeedback {
    private val provider = ScrollFeedbackProvider.createProvider(view)

    override fun item(deviceId: Int) =
        provider.onSnapToItem(deviceId, InputDevice.SOURCE_ROTARY_ENCODER, MotionEvent.AXIS_SCROLL)

    override fun limit(deviceId: Int, atStart: Boolean) =
        provider.onScrollLimit(deviceId, InputDevice.SOURCE_ROTARY_ENCODER, MotionEvent.AXIS_SCROLL, atStart)
}

val LocalCrownFeedback = compositionLocalOf { CrownFeedback.Silent }

/**
 * The crown of a card list: a tick as each card passes the middle of the screen from API 36
 * ([crownTicks]), the system's tick per distance before. The library's haptics can only tick
 * per distance on a free glide, and the system's constants for API 34 and 35 are out of the
 * app's reach (compose-foundation 1.7.2, Haptics.kt:150-155).
 *
 * Pass [behavior] as the list's rotaryScrollableBehavior and add [modifier] to its modifier.
 */
@Stable
class CardCrown internal constructor(val behavior: RotaryScrollableBehavior, val modifier: Modifier)

@Composable
fun rememberCardCrown(state: TransformingLazyColumnState): CardCrown {
    val input = rememberCrownInput(state)
    val behavior = rememberCrownBehavior(state, systemTicks = LocalCrownTicks.current && Build.VERSION.SDK_INT < ITEM_TICKS_API)
    return remember(state, input, behavior) { CardCrown(behavior, Modifier.crownInput(input).crownTicks(state, input)) }
}

/**
 * Plays [LocalCrownFeedback] for a list the crown turns, from API 36. An item tick plays when
 * the item nearest the middle of the screen changes while [input] is turning, so a touch never
 * ticks, and neither does a scroll the app starts once the crown rests. A crown event that
 * pushes into an end plays one limit per gesture. Both follow the Haptics setting
 * ([LocalCrownTicks]) at the moment they play.
 */
fun Modifier.crownTicks(state: TransformingLazyColumnState, input: CrownInput): Modifier =
    if (Build.VERSION.SDK_INT >= ITEM_TICKS_API) this then CrownTicksElement(state, input) else this

private data class CrownTicksElement(val state: TransformingLazyColumnState, val input: CrownInput) : ModifierNodeElement<CrownTicksNode>() {
    override fun create() = CrownTicksNode(state, input)

    override fun update(node: CrownTicksNode) = node.update(state, input)

    override fun InspectorInfo.inspectableProperties() {
        name = "crownTicks"
        properties["state"] = state
        properties["input"] = input
    }
}

private class CrownTicksNode(
    private var state: TransformingLazyColumnState,
    private var input: CrownInput,
) : Modifier.Node(), RotaryInputModifierNode, CompositionLocalConsumerModifierNode {
    private var watch: Job? = null
    private var lastEventMs = -1L
    private var limitPlayed = false

    override fun onAttach() {
        watch = coroutineScope.launch { watchMiddle() }
    }

    override fun onDetach() {
        watch = null
    }

    fun update(state: TransformingLazyColumnState, input: CrownInput) {
        this.state = state
        this.input = input
        if (isAttached) {
            watch?.cancel()
            watch = coroutineScope.launch { watchMiddle() }
        }
    }

    /** Ticks in the frame after the middle item changes, as the fleet ring's highlight steps. */
    private suspend fun watchMiddle() {
        var middle: Any? = null
        var lastTick = Long.MIN_VALUE / 2
        snapshotFlow { middleKey(state) }.collect { key ->
            val moved = middle != null && key != null && key != middle
            if (key != null) middle = key
            if (!moved || !input.turning) return@collect
            withFrameMillis { now ->
                if (isAttached && now - lastTick >= TICK_GAP_MS) {
                    lastTick = now
                    if (currentValueOf(LocalCrownTicks)) currentValueOf(LocalCrownFeedback).item(input.deviceId)
                }
            }
        }
    }

    override fun onPreRotaryScrollEvent(event: RotaryScrollEvent): Boolean {
        if (lastEventMs < 0 || event.uptimeMillis - lastEventMs > GESTURE_GAP_MS) limitPlayed = false
        lastEventMs = event.uptimeMillis
        // The library's own test for an end (compose-foundation 1.7.2, Haptics.kt:386-387).
        val delta = event.verticalScrollPixels
        val atStart = delta < 0 && !state.canScrollBackward
        val atEnd = delta > 0 && !state.canScrollForward
        if (!atStart && !atEnd) {
            limitPlayed = false
        } else if (!limitPlayed) {
            limitPlayed = true
            if (currentValueOf(LocalCrownTicks)) currentValueOf(LocalCrownFeedback).limit(event.inputDeviceId, atStart)
        }
        return false
    }

    override fun onRotaryScrollEvent(event: RotaryScrollEvent): Boolean = false
}

/** The key of the visible item whose center is nearest the middle of the viewport. */
internal fun middleKey(state: TransformingLazyColumnState): Any? {
    val info = state.layoutInfo
    val mid = info.viewportSize.height / 2
    var nearest: Any? = null
    var distance = Int.MAX_VALUE
    for (item in info.visibleItems) {
        val d = abs(item.offset + item.transformedHeight / 2 - mid)
        if (d < distance) {
            nearest = item.key
            distance = d
        }
    }
    return nearest
}

/** The API level where card lists tick per item: the library's platform haptics start there. */
private const val ITEM_TICKS_API = Build.VERSION_CODES.BAKLAVA

/** At most one item tick per this many ms: the library's throttle (Haptics.kt:90). */
private const val TICK_GAP_MS = 30L

/** A crown gesture ends after this long without an event: the library's gap (RotaryScrollable.kt:911). */
internal const val GESTURE_GAP_MS = 200L
