package dev.rmng.watch.wear.ui.motion

import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.wear.compose.foundation.BasicSwipeToDismissBox
import androidx.wear.compose.foundation.rememberSwipeToDismissBoxState
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.util.lerp
import dev.rmng.watch.wear.ui.theme.RmngColors

/**
 * The container transform between a tapped card and the screen it opens (`watch/design/DESIGN.md`, signature
 * element 4), built by hand because `SharedTransitionLayout` cannot pair Wear navigation
 * destinations (see [ExpandingOverlay]).
 *
 * The card records its bounds, color and the bounds of its title and dot with [ExpandSource]
 * when tapped. [ExpandingOverlay] grows from those bounds to the full screen, crossfading the
 * card color into black, while [ContainerTransformScope.sharedElement] flies the title and the
 * dot from the card to their new place.
 */
@Stable
class ExpandOrigin {
    private var pending: Launch? = null
    private val cards = HashMap<String, Card>()

    /** The covered screen inside [coveredBy]'s layer, where [current] measures the cards. */
    internal var stage: LayoutCoordinates? = null

    /**
     * How far an overlay covers the screen it opened from, 0 to 1. The screen underneath reads
     * it in a graphicsLayer to sink back while the overlay grows ([Modifier.coveredBy]).
     */
    var cover by mutableFloatStateOf(0f)
        internal set

    /** True while an overlay covers the screen it opened from completely. */
    val hidden: Boolean get() = cover >= HIDDEN_COVER

    /** What one tap recorded, in root coordinates. */
    class Launch(
        val key: String,
        val bounds: Rect,
        val color: Color,
        val corner: Float,
        val shared: Map<String, Rect>,
        val atMs: Long,
    )

    fun launch(key: String, source: ExpandSource, color: Color, corner: Float) {
        pending = source.toLaunch(key, color, corner) ?: return
    }

    /**
     * Records a launch from the registered card of [key] where it stands now, as a tap on it
     * would, for an open that no tap started: a deep link. False when that card is not laid out.
     */
    fun launchFromCard(key: String): Boolean {
        pending = current(key) ?: return false
        return true
    }

    /** The launch for [key] if it is fresh, once. A screen restored later opens without a transform. */
    fun take(key: String): Launch? {
        val p = pending ?: return null
        pending = null
        return p.takeIf { it.key == key && SystemClock.uptimeMillis() - it.atMs < FRESH_MS }
    }

    /**
     * Keeps the card of [key] at hand while it is composed, so an overlay whose content moved on
     * to [key] can close into that card ([current]). [color] is read as the close starts.
     */
    fun register(key: String, source: ExpandSource, color: () -> Color, corner: Float) {
        cards[key] = Card(source, color, corner)
    }

    /** The card of [key] left the screen. A newer card of the same key stays. */
    fun unregister(key: String, source: ExpandSource) {
        if (cards[key]?.source === source) cards.remove(key)
    }

    /**
     * A launch from the registered card of [key] where it stands now, or null when it is not
     * laid out.
     *
     * The bounds are local to the stage, the covered screen inside [coveredBy]'s layer. Bounds in
     * root would include that layer's sink to 94%, but a close ends at cover 0, where the card
     * stands at its stage bounds. The stage fills the screen, so at cover 0 these equal the root
     * bounds that a tap records.
     */
    fun current(key: String): Launch? {
        val card = cards[key] ?: return null
        val stage = stage?.takeIf { it.isAttached } ?: return null
        val bounds = card.source.bounds(stage) ?: return null
        return Launch(key, bounds, card.color(), card.corner, card.source.sharedBounds(stage), SystemClock.uptimeMillis())
    }

    private class Card(val source: ExpandSource, val color: () -> Color, val corner: Float)

    private companion object {
        const val FRESH_MS = 1_500L
    }
}

val LocalExpandOrigin = staticCompositionLocalOf { ExpandOrigin() }

/** Tracks the bounds of a card and its shared parts, for [ExpandOrigin.launch]. */
@Stable
class ExpandSource {
    private var container: LayoutCoordinates? = null
    private val parts = HashMap<String, LayoutCoordinates>()

    /** On the card itself. */
    fun Modifier.container(): Modifier = onGloballyPositioned { container = it }

    /** On a part that travels to the opened screen, such as "title" or "dot". */
    fun Modifier.part(name: String): Modifier = onGloballyPositioned { parts[name] = it }

    internal fun bounds(): Rect? = container?.takeIf { it.isAttached }?.boundsInRoot()

    internal fun sharedBounds(): Map<String, Rect> =
        parts.filterValues { it.isAttached }.mapValues { it.value.boundsInRoot() }

    /** The card's bounds in [stage]'s coordinates, unclipped. */
    internal fun bounds(stage: LayoutCoordinates): Rect? =
        container?.takeIf { it.isAttached }?.let { stage.localBoundingBoxOf(it, clipBounds = false) }

    internal fun sharedBounds(stage: LayoutCoordinates): Map<String, Rect> =
        parts.filterValues { it.isAttached }.mapValues { stage.localBoundingBoxOf(it.value, clipBounds = false) }

    /** A launch from where the card and its parts stand now, or null when the card is not laid out. */
    internal fun toLaunch(key: String, color: Color, corner: Float): ExpandOrigin.Launch? {
        val bounds = bounds() ?: return null
        return ExpandOrigin.Launch(key, bounds, color, corner, sharedBounds(), SystemClock.uptimeMillis())
    }
}

/** The opened screen's side of the transform. */
@Stable
class ContainerTransformScope internal constructor(
    internal val launch: ExpandOrigin.Launch?,
    private val progress: Animatable<Float, *>,
) {
    private val finals = HashMap<String, androidx.compose.runtime.MutableState<Rect?>>()

    /**
     * True until the screen stands at full size: while it grows from its card or fades in, and
     * while it shrinks back into the card or fades away.
     */
    val moving: Boolean by derivedStateOf { progress.value < 1f }

    /** True when the tapped card recorded a part called [name]. */
    fun hasPart(name: String): Boolean = launch?.shared?.containsKey(name) == true

    /**
     * Moves this element from the card part of the same [name] to its own place as the screen
     * opens (and back as it closes): it starts at the card part's position.
     * Give it its content's size (no fillMaxWidth), so the two boxes match.
     *
     * A part without [textScale] starts at the card part's height. Text that wraps differently
     * in the card than here passes its font size ratio (card over screen) as [textScale]: it
     * starts at that scale, or smaller when it would be wider than the card part.
     */
    fun Modifier.sharedElement(name: String, textScale: Float? = null): Modifier {
        val from = launch?.shared?.get(name) ?: return this
        val final = finals.getOrPut(name) { mutableStateOf(null) }
        return this
            .onGloballyPositioned { if (progress.value >= 1f || final.value == null) final.value = it.boundsInRoot() }
            .graphicsLayer {
                val to = final.value ?: return@graphicsLayer
                val p = progress.value
                if (p >= 1f) return@graphicsLayer
                fly(from, to, 1f - p, textScale)
            }
    }

    /**
     * Like [sharedElement] for a part whose place on this screen is out of view (a title above
     * the fold): this stand-in flies from the card part toward [name]'s place here and fades out
     * over the first part of the transform, so the card's content does not vanish at once.
     */
    fun Modifier.departing(name: String, textScale: Float? = null): Modifier {
        val from = launch?.shared?.get(name) ?: return this
        val final = finals.getOrPut("departing:$name") { mutableStateOf(null) }
        return this
            .onGloballyPositioned { if (final.value == null) final.value = it.boundsInRoot() }
            .graphicsLayer {
                val to = final.value
                val p = progress.value
                if (to == null || p >= 1f) {
                    alpha = 0f
                    return@graphicsLayer
                }
                fly(from, to, 1f - p, textScale)
                val t = (p / DEPART_FADE).coerceIn(0f, 1f)
                alpha = 1f - t * t * (3f - 2f * t)
            }
    }

    /** Places a layer at [to] as far back toward [from] as [e] says (1: at the card part). */
    private fun androidx.compose.ui.graphics.GraphicsLayerScope.fly(from: Rect, to: Rect, e: Float, textScale: Float?) {
        val start = when {
            textScale != null -> if (to.width > 0f) minOf(textScale, from.width / to.width) else textScale
            to.height > 0f -> from.height / to.height
            else -> 1f
        }
        val s = lerp(1f, start, e)
        transformOrigin = TransformOrigin(0f, 0f)
        scaleX = s
        scaleY = s
        translationX = (from.left - to.left) * e
        translationY = (from.top - to.top) * e
    }

    /**
     * Fades and lifts the content that is new on this screen once the container has mostly
     * grown, staggered by [index]. It leaves first when the screen shrinks back.
     */
    fun Modifier.revealed(index: Int = 0): Modifier {
        if (launch == null) return this
        val delay = 0.34f + 0.06f * index.coerceAtMost(Motion.STAGGER_CAP)
        return graphicsLayer {
            val p = progress.value
            val local = ((p - delay) / (1f - delay)).coerceIn(0f, 1f)
            alpha = local
            translationY = (1f - local) * 14f * density
        }
    }
}

/**
 * A screen that opens over the current one from a tapped card (`watch/design/DESIGN.md`, signature element
 * 4) and closes back into it.
 *
 * Opening: the card's bounds grow to the full round screen while its color gives way to
 * [background]. Parts marked with [ContainerTransformScope.sharedElement] fly from the card,
 * the rest arrives with [ContainerTransformScope.revealed]. Without a fresh launch for [key]
 * (a restore, reduced motion) it fades and settles in from 92%.
 *
 * Closing is the system back gesture. On API 36 and later it is predictive: the screen scales
 * down as it is dragged and, on release, shrinks back into the card. On API 34 and 35 the
 * Wear swipe-to-dismiss slides it away. [onClosed] runs when it is gone.
 *
 * The content can move on from what the card opened (the session deck shows another session).
 * As a back gesture starts, the overlay calls [onBackStarted], then asks [rebuildOnBack]. True
 * means the content moved on: the screen then shrinks into the card of [closeTo] as it stands now
 * ([ExpandOrigin.current]), or fades when that card is not registered or laid out.
 *
 * Why an overlay and not a navigation destination: Wear's `SwipeDismissableNavHost` gives its
 * destinations no `AnimatedVisibilityScope`, so `SharedTransitionLayout` cannot pair two of
 * them, and on API 36 and later it slides every new destination in from the right, which no
 * expand can hide. Screens opened from the overlay (sessions, chat, screenshot) are ordinary
 * destinations and come back to it.
 */
@Composable
fun ExpandingOverlay(
    key: String,
    onClosed: () -> Unit,
    modifier: Modifier = Modifier,
    background: Color = RmngColors.Bg,
    closeTo: () -> String = { key },
    rebuildOnBack: () -> Boolean = { false },
    onBackStarted: () -> Unit = {},
    content: @Composable BoxScope.(ContainerTransformScope) -> Unit,
) {
    val origin = LocalExpandOrigin.current
    val motion = LocalMotion.current
    var launch by remember(key) { mutableStateOf(origin.take(key)?.takeIf { !motion.reduced }) }
    val closeKey by rememberUpdatedState(closeTo)
    val rebuild by rememberUpdatedState(rebuildOnBack)
    val backStarted by rememberUpdatedState(onBackStarted)
    val progress = remember(key) { Animatable(0f) }
    val back = remember(key) { Animatable(0f) }
    val scope = remember(launch, progress) { ContainerTransformScope(launch, progress) }
    val closedNow by rememberUpdatedState(onClosed)
    var closing by remember { mutableStateOf(false) }
    val coroutines = rememberCoroutineScope()

    LaunchedEffect(key) {
        progress.animateTo(1f, if (launch != null) motion.timed(TRANSFORM_MS, easing = Motion.EmphasizedDecelerate) else motion.settle())
    }
    // The screen underneath sinks back as this grows, and comes forward as it is dragged away.
    LaunchedEffect(key) {
        snapshotFlow { (progress.value * (1f - 0.6f * back.value)).coerceIn(0f, 1f) }.collect { origin.cover = it }
    }
    DisposableEffect(key) { onDispose { origin.cover = 0f } }

    suspend fun collapse() {
        closing = true
        coroutineScope {
            launch { back.animateTo(0f, motion.snappy()) }
            progress.animateTo(0f, motion.timed(if (launch != null) COLLAPSE_MS else Motion.SHORT_MS, easing = Motion.EmphasizedAccelerate))
        }
        closedNow()
    }

    PredictiveBackHandler(enabled = !closing) { events ->
        backStarted()
        if (rebuild() && !motion.reduced) launch = origin.current(closeKey())
        try {
            events.collect { back.snapTo(it.progress) }
            coroutines.launch { collapse() }
        } catch (e: CancellationException) {
            coroutines.launch { back.animateTo(0f, motion.snappy()) }
            throw e
        }
    }

    val l = launch
    val layer = Modifier
        .fillMaxSize()
        // The screen under the overlay gets no touches while it is up.
        .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
        .then(
            if (l != null) {
                Modifier.grows(l, { progress.value }, { back.value }, background)
            } else {
                Modifier
                    .graphicsLayer {
                        val p = progress.value
                        val b = back.value
                        alpha = p.coerceIn(0f, 1f)
                        val s = lerp(0.92f, 1f, p) * (1f - DRAG_SHRINK * b)
                        scaleX = s
                        scaleY = s
                        if (b > 0f) {
                            clip = true
                            shape = CircleShape
                        }
                    }
                    .drawBehind { drawRect(background) }
            },
        )

    if (Build.VERSION.SDK_INT <= LAST_SWIPE_TO_DISMISS_API) {
        val swipe = rememberSwipeToDismissBoxState()
        BasicSwipeToDismissBox(onDismissed = { closedNow() }, state = swipe, modifier = modifier) { isBackground ->
            if (!isBackground) Box(layer) { content(scope) }
        }
    } else {
        Box(modifier.then(layer)) { content(scope) }
    }
}

/**
 * Grows the layout out of [launch]'s card as [grow] runs from 0 to 1, the incoming side of the
 * container transform (`watch/design/DESIGN.md`, signature element 4): the clip runs from the
 * card's bounds and corner to the round screen, and the card's color gives way to [background]
 * from 0.4 to 0.9 of the way. At 1 nothing clips. Pair it with a [ContainerTransformScope] on
 * the same launch and progress, so the card's parts fly to their places.
 */
fun Modifier.growFrom(launch: ExpandOrigin.Launch, grow: () -> Float, background: Color = RmngColors.Bg): Modifier =
    grows(launch, grow, back = { 0f }, background)

/**
 * [growFrom], and as a predictive back gesture drags it by [back] (0 to 1), it shrinks to 90%
 * and clips to the round screen.
 */
private fun Modifier.grows(launch: ExpandOrigin.Launch, grow: () -> Float, back: () -> Float, background: Color): Modifier =
    layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) {
            // The card's bounds are in root coordinates. Reading the position here places the
            // layer again when it moves.
            val at = coordinates?.positionInRoot() ?: Offset.Zero
            placeable.placeWithLayer(0, 0) {
                val p = grow()
                val b = back()
                val s = 1f - DRAG_SHRINK * b
                scaleX = s
                scaleY = s
                if (p < 1f || b > 0f) {
                    clip = true
                    shape = GrowShape(launch.bounds.translate(-at.x, -at.y), launch.corner, p)
                }
            }
        }
    }.drawBehind {
        // The card color holds while the card grows, then gives way to the screen's black.
        val k = ((grow() - 0.4f) / 0.5f).coerceIn(0f, 1f)
        drawRect(lerp(launch.color, background, k))
    }

/**
 * The screen an [ExpandingOverlay] opened from: it dims and sinks to 94% while the overlay
 * covers it, so the overlay reads as rising out of it. It is the overlay's stage: inside its
 * layer, cards registered with [ExpandOrigin.register] are measured for a close.
 *
 * From API 36 it draws nothing while [ExpandOrigin.hidden]: the opaque overlay hides it, and
 * the first back frame lowers the cover. On API 34 and 35 the swipe to dismiss slides the
 * overlay off while the cover stays full, so the screen keeps drawing there.
 */
fun Modifier.coveredBy(origin: ExpandOrigin): Modifier {
    val layer = graphicsLayer {
        val c = origin.cover
        if (c <= 0f) return@graphicsLayer
        alpha = 1f - COVER_DIM * c
        val s = 1f - COVER_SHRINK * c
        scaleX = s
        scaleY = s
    }.onPlaced { origin.stage = it }
    if (Build.VERSION.SDK_INT <= LAST_SWIPE_TO_DISMISS_API) return layer
    return layer.drawWithContent { if (!origin.hidden) drawContent() }
}

/**
 * Sinks the layout away under something growing over it, by [p] from 0 to 1: it shrinks to 94%
 * as [coveredBy] does and moves [travel] px down (up when negative). Unlike a covered screen it
 * does not come back, so it fades out, faster than the growth covers it: the edge the growth
 * reaches last shows no second copy of what moved there. It stops drawing once covered.
 */
fun Modifier.sinksUnder(p: () -> Float, travel: Float): Modifier = graphicsLayer {
    val c = p()
    alpha = (1f - c) * (1f - c)
    val s = 1f - COVER_SHRINK * c
    scaleX = s
    scaleY = s
    translationY = travel * c
}.drawWithContent { if (p() < HIDDEN_COVER) drawContent() }

/** A rounded rectangle that grows from [from] to the full size, its corners to a circle. */
internal class GrowShape(private val from: Rect, private val corner: Float, private val p: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val left = lerp(from.left, 0f, p)
        val top = lerp(from.top, 0f, p)
        val right = lerp(from.right, size.width, p)
        val bottom = lerp(from.bottom, size.height, p)
        val radius = lerp(corner, size.minDimension / 2f, p)
        return Outline.Rounded(RoundRect(left, top, right, bottom, CornerRadius(radius)))
    }
}

/** The cover at which an overlay hides the screen under it. */
private const val HIDDEN_COVER = 0.999f

/** How far a covered screen dims and shrinks at full cover. */
private const val COVER_DIM = 0.55f
private const val COVER_SHRINK = 0.06f

/** A predictive back drag shrinks the overlay by up to this share. */
private const val DRAG_SHRINK = 0.1f

/** A departing stand-in is gone by this share of the transform. */
private const val DEPART_FADE = 0.45f

private const val TRANSFORM_MS = 480
private const val COLLAPSE_MS = 360

/** The last API where Wear dismisses by its own swipe, not the system back gesture. */
private const val LAST_SWIPE_TO_DISMISS_API = 35
