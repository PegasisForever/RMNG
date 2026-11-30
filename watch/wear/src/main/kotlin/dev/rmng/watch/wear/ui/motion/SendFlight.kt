package dev.rmng.watch.wear.ui.motion

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.util.lerp
import kotlin.math.roundToInt

/** Where a sent message's bubble takes off from. */
sealed interface FlightStart {
    val bounds: Rect

    /** The voice orb, collapsing: a circle in the orb's gradient. */
    data class Orb(override val bounds: Rect, val tint: OrbTint) : FlightStart

    /** A quick reply chip or a reply button: a rounded rectangle in [color]. */
    data class Chip(override val bounds: Rect, val color: Color, val corner: Float) : FlightStart
}

/**
 * Sent messages in the air (`watch/design/DESIGN.md`, signature element 6): the orb or the tapped chip
 * becomes a green glass bubble that flies to where the message lands in the thread.
 *
 * The thread marks its bubbles with [landing], keyed by the send's key, and hides a bubble
 * while [flying] says it is still in the air. [FlightLayer] draws the flights over the screen
 * and hands each one to its bubble in the list on the frame it lands, at the same bounds, so
 * the swap does not show.
 */
@Stable
class FlightDeck {
    internal class Flight(val key: String, val text: String, val start: FlightStart) {
        val progress = Animatable(0f)
    }

    internal val flights = mutableStateListOf<Flight>()
    private val targets = HashMap<String, LayoutCoordinates>()

    /** True while the bubble of [key] is still in the air: its place in the list stays empty. */
    fun flying(key: String): Boolean = flights.any { it.key == key }

    /** True while any bubble is in the air. */
    val inFlight: Boolean get() = flights.isNotEmpty()

    /** Sends the bubble of [key] with [text] from [start] to its place in the list. */
    fun launch(key: String, text: String, start: FlightStart) {
        if (flights.none { it.key == key }) flights += Flight(key, text, start)
    }

    /** On a thread bubble: where the flight of [key] lands. */
    fun Modifier.landing(key: String): Modifier = onGloballyPositioned { targets[key] = it }

    /**
     * Where the bubble of [key] is: its bounds on screen (with any scale the list puts on it)
     * and its own laid out size.
     */
    internal fun target(key: String): Pair<Rect, IntSize>? {
        val c = targets[key]?.takeIf { it.isAttached } ?: return null
        val b = c.boundsInRoot().takeIf { it.width > 0f } ?: return null
        return b to c.size
    }

    internal fun landed(f: Flight) {
        flights.remove(f)
    }
}

/**
 * Draws the [deck]'s flights. Put it over the thread, filling the screen. [bubble] draws the
 * bubble as the thread does, so a flight ends looking exactly like what it lands on.
 * [fallback] is where a flight heads while its bubble is not laid out yet (root coordinates,
 * from the layer's size).
 */
@Composable
fun FlightLayer(
    deck: FlightDeck,
    modifier: Modifier = Modifier,
    fallback: (Size) -> Rect = { s -> Rect(s.width * 0.42f, s.height * 0.58f, s.width * 0.86f, s.height * 0.68f) },
    onLaunch: () -> Unit = {},
    bubble: @Composable BoxScope.(text: String, surface: () -> Float) -> Unit,
) {
    val motion = LocalMotion.current
    var origin by remember { mutableStateOf(Rect.Zero) }
    Box(modifier.fillMaxSize().onGloballyPositioned { origin = it.boundsInRoot() }.clearAndSetSemantics { }) {
        for (f in deck.flights) {
            key(f.key) {
                LaunchedEffect(f) {
                    onLaunch()
                    f.progress.animateTo(1f, motion.timed(FLIGHT_MS, easing = Motion.EmphasizedDecelerate))
                    deck.landed(f)
                }
                Flying(deck, f, origin, fallback, bubble)
            }
        }
    }
}

@Composable
private fun BoxScope.Flying(
    deck: FlightDeck,
    f: FlightDeck.Flight,
    origin: Rect,
    fallback: (Size) -> Rect,
    bubble: @Composable BoxScope.(text: String, surface: () -> Float) -> Unit,
) {
    // The landing bounds on screen, and the bubble's own size there (the list may scale it).
    fun landing(): Pair<Rect, IntSize> {
        val t = deck.target(f.key)
        if (t != null) return t.first.translate(-origin.left, -origin.top) to t.second
        val r = fallback(origin.size)
        return r to IntSize(r.width.roundToInt(), r.height.roundToInt())
    }
    fun target(): Rect = landing().first
    val start = f.start.bounds.translate(-origin.left, -origin.top)

    /** The flight's bounds at [p], in this layer. */
    fun at(p: Float): Rect {
        val t = target()
        val e = p.coerceIn(0f, 1f)
        // An arc, not a line: an orb drifts sideways first, a chip rises first.
        val ctrl = if (f.start is FlightStart.Orb) Offset(t.center.x, start.center.y) else Offset(start.center.x, t.center.y)
        val c = bezier(start.center, ctrl, t.center, e)
        val w = lerp(start.width, t.width, e)
        val h = lerp(start.height, t.height, e)
        return Rect(c.x - w / 2f, c.y - h / 2f, c.x + w / 2f, c.y + h / 2f)
    }

    // The start shape: the orb's gradient disc or the chip, shrinking into the bubble.
    Canvas(Modifier.fillMaxSize()) {
        val p = f.progress.value
        val fade = 1f - smooth(0f, 0.5f, p)
        if (fade <= 0f) return@Canvas
        val r = at(p)
        val t = target()
        val corner = lerp(minOf(start.width, start.height) / 2f, t.height * 0.42f, p.coerceIn(0f, 1f))
        when (val s = f.start) {
            is FlightStart.Orb -> drawRoundRect(
                Brush.radialGradient(
                    0f to s.tint.light,
                    0.45f to s.tint.mid,
                    1f to s.tint.deep,
                    center = Offset(r.center.x - 0.3f * r.width / 2f, r.center.y - 0.4f * r.height / 2f),
                    radius = maxOf(r.width, r.height) * 0.95f,
                ),
                topLeft = r.topLeft,
                size = r.size,
                cornerRadius = CornerRadius(minOf(corner, r.minDimension / 2f)),
                alpha = fade,
            )
            is FlightStart.Chip -> drawRoundRect(
                s.color,
                topLeft = r.topLeft,
                size = r.size,
                cornerRadius = CornerRadius(lerp(s.corner, t.height * 0.42f, p.coerceIn(0f, 1f)).coerceAtMost(r.minDimension / 2f)),
                alpha = fade,
            )
        }
    }

    // The bubble itself, laid out at its landing size and carried along the arc.
    Box(
        Modifier
            .layout { measurable, _ ->
                // Read the progress here too: the bubble below may grow as the list settles,
                // so the flight measures again each frame.
                f.progress.value
                val own = landing().second
                val placeable = measurable.measure(Constraints.fixed(own.width.coerceAtLeast(1), own.height.coerceAtLeast(1)))
                layout(placeable.width, placeable.height) { placeable.place(0, 0) }
            }
            .graphicsLayer {
                val p = f.progress.value
                val own = landing().second
                val r = at(p)
                // Uniform scale, centered on the arc: the text never stretches.
                transformOrigin = TransformOrigin(0f, 0f)
                val s = if (own.width > 0) r.width / own.width else 1f
                scaleX = s
                scaleY = s
                translationX = r.left
                translationY = r.center.y - own.height * s / 2f
                // A chip already shows the words: they stay. The orb's words come in as it shrinks.
                alpha = if (f.start is FlightStart.Chip) 1f else smooth(0.05f, 0.45f, p).coerceAtLeast(FAINTEST)
            },
    ) {
        bubble(f.text) { smooth(0.1f, 0.55f, f.progress.value) }
    }
}

private fun bezier(a: Offset, c: Offset, b: Offset, t: Float): Offset {
    val u = 1f - t
    return Offset(u * u * a.x + 2 * u * t * c.x + t * t * b.x, u * u * a.y + 2 * u * t * c.y + t * t * b.y)
}

private fun smooth(from: Float, to: Float, x: Float): Float {
    val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/** One flight, from take off to landing. */
const val FLIGHT_MS = 560
