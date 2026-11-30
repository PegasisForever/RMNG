package dev.rmng.watch.wear.ui.motion

import android.text.format.DateFormat
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.AmbientMode
import androidx.wear.compose.foundation.AmbientModeManager
import androidx.wear.compose.foundation.AmbientTickEffect
import androidx.wear.compose.foundation.LocalAmbientModeManager
import androidx.wear.compose.material3.ButtonColors
import androidx.wear.compose.material3.CardColors
import androidx.wear.compose.material3.TimeSource
import dev.rmng.watch.wear.ui.theme.AmbientInk
import dev.rmng.watch.wear.ui.theme.RmngColors
import kotlinx.coroutines.flow.StateFlow

/**
 * The app's view of ambient mode (DESIGN.md, "Ambient"): with the wrist down the watch keeps the
 * app on screen, dimmed, and wakes it about once a minute. It reads the [AmbientModeManager] of
 * [LocalAmbientModeManager]: MainActivity provides the platform's, tests a fake one.
 *
 * Read [active] in composition to pick a part's ambient form. Read [dim] in a draw or layer
 * lambda to fade between the two forms: it is 1 in ambient and falls back to 0 as the wrist
 * rises. Whatever changes in ambient changes on [ticks].
 */
@Stable
class Ambient internal constructor(private val manager: AmbientModeManager?) {
    private val mode: AmbientMode get() = manager?.currentAmbientMode ?: AmbientMode.Interactive

    /** True while the watch shows the app in ambient mode. */
    val active: Boolean get() = mode is AmbientMode.Ambient

    /** The display asks for burn-in protection: the screen moves by [shift] on each tick. */
    val burnIn: Boolean get() = (mode as? AmbientMode.Ambient)?.isBurnInProtectionRequired == true

    /** The ambient ticks so far, about one a minute. */
    var ticks by mutableIntStateOf(0)
        private set

    internal val wake = Animatable(0f)

    /** 1 in ambient, falling to 0 over the wake. */
    val dim: Float get() = if (active) 1f else wake.value

    /** The screen's offset for burn-in protection on this tick, in px. Zero unless [burnIn] in ambient. */
    fun shift(): IntOffset = if (active && burnIn) burnInShift(ticks) else IntOffset.Zero

    internal fun tick() {
        ticks++
    }

    companion object {
        /** No manager: always interactive. */
        val Interactive = Ambient(null)
    }
}

/** The ambient state of the screen. The theme provides it ([rememberAmbient]). */
val LocalAmbient = staticCompositionLocalOf { Ambient.Interactive }

/**
 * The ambient state of [manager]: counts its ticks and runs the wake, on the [wake] motion's
 * entrance ([Motion.MEDIUM_MS], or a short fade when reduced). Entering ambient takes no time.
 */
@Composable
internal fun rememberAmbient(manager: AmbientModeManager?, wake: MotionSpec): Ambient {
    val ambient = remember(manager) { Ambient(manager) }
    if (manager == null) return ambient
    manager.AmbientTickEffect { ambient.tick() }
    val spec by rememberUpdatedState(wake)
    val on = ambient.active
    LaunchedEffect(ambient, on) {
        if (on) {
            ambient.wake.snapTo(1f)
        } else if (ambient.wake.value > 0f) {
            ambient.wake.animateTo(0f, spec.enter(Motion.MEDIUM_MS))
        }
    }
    return ambient
}

/**
 * The 9 burn-in positions the screen steps through, one per tick: centered, then around a
 * square [BURN_IN_SHIFT_PX] from it. The content stays [AMBIENT_EDGE_PX] in from the bezel, so
 * a step never pushes it off the round screen.
 */
fun burnInShift(tick: Int): IntOffset {
    val (x, y) = BurnInSteps[tick.mod(BurnInSteps.size)]
    return IntOffset(x * BURN_IN_SHIFT_PX, y * BURN_IN_SHIFT_PX)
}

private val BurnInSteps = listOf(0 to 0, 1 to 0, 1 to 1, 0 to 1, -1 to 1, -1 to 0, -1 to -1, 0 to -1, 1 to -1)

/** How far a burn-in step moves the screen. */
const val BURN_IN_SHIFT_PX = 3

/** What stays lit in ambient keeps this far in from the bezel (Google's burn-in margin). */
const val AMBIENT_EDGE_PX = 10

/** The outline that stands in for a fill in ambient. */
val AMBIENT_LINE: Dp = 1.dp

/**
 * The app's screen: in ambient it moves a few px on each tick when the display asks for burn-in
 * protection. As the wrist rises it settles back from 98% over black while its parts fill in
 * ([Ambient.dim]), or only fills in under reduced motion.
 */
@Composable
fun AmbientHost(content: @Composable () -> Unit) {
    val ambient = LocalAmbient.current
    val reduced = LocalMotion.current.reduced
    fun waking(): Float = if (ambient.active || reduced) 0f else ambient.dim
    Box(
        Modifier
            .fillMaxSize()
            .drawBehind { if (waking() > 0f) drawRect(RmngColors.Bg) }
            .offset { ambient.shift() }
            .graphicsLayer {
                val w = waking()
                if (w > 0f) {
                    val s = lerp(1f, WAKE_SCALE, w)
                    scaleX = s
                    scaleY = s
                }
            },
    ) { content() }
}

private const val WAKE_SCALE = 0.98f

/**
 * Collects like collectAsStateWithLifecycle, for a screen's live data: interactive it is the
 * flow's value at once. In ambient the value holds and takes the newest on each tick, so a
 * stream that keeps arriving changes the dimmed screen at most once a minute. The stream itself
 * keeps running.
 */
@Composable
fun <T> StateFlow<T>.collectAsHeldState(): State<T> {
    val live = collectAsStateWithLifecycle()
    val ambient = LocalAmbient.current
    return remember(live, ambient) {
        derivedStateOf {
            if (ambient.active) {
                ambient.ticks
                Snapshot.withoutReadObservation { live.value }
            } else {
                live.value
            }
        }
    }
}

/**
 * [value] held as [collectAsHeldState] holds a flow: interactive it is [value] at once. In ambient
 * it holds and takes the newest on each tick. For screen state that is not a flow, such as a
 * notice with a timer of its own.
 */
@Composable
fun <T> heldInAmbient(value: T): T {
    val latest = rememberUpdatedState(value)
    val ambient = LocalAmbient.current
    val held by remember(ambient) {
        derivedStateOf {
            if (ambient.active) {
                ambient.ticks
                Snapshot.withoutReadObservation { latest.value }
            } else {
                latest.value
            }
        }
    }
    return held
}

/**
 * The curved time's source in ambient: the time at the last tick, or at entering ambient, so
 * the time and the rest of the dimmed screen change together.
 */
internal class AmbientTimeSource(private val ambient: Ambient, private val format: String, private val clock: () -> Long) : TimeSource {
    @Composable
    override fun currentTime(): String {
        val tick = ambient.ticks
        return remember(tick, format) { DateFormat.format(format, clock()).toString() }
    }
}

/**
 * Draws [color] in [shape] behind the content, as `background` does. In ambient it draws an
 * [AMBIENT_LINE] outline of the shape in [line] instead, inside the bounds, and the two
 * crossfade over the wake. [opaque]: for a chip that floats over other content, the outline's
 * inside is black in ambient, so what lies under the chip does not show through it.
 */
fun Modifier.ambientFill(color: Color, shape: Shape = RectangleShape, line: Color = AmbientInk.line(color), opaque: Boolean = false): Modifier =
    this then AmbientFillElement(color, shape, line, opaque)

private data class AmbientFillElement(val color: Color, val shape: Shape, val line: Color, val opaque: Boolean) : ModifierNodeElement<AmbientFillNode>() {
    override fun create() = AmbientFillNode(color, shape, line, opaque)

    override fun update(node: AmbientFillNode) {
        node.color = color
        node.shape = shape
        node.line = line
        node.opaque = opaque
        node.forget()
        node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "ambientFill"
        properties["color"] = color
        properties["shape"] = shape
        properties["line"] = line
        properties["opaque"] = opaque
    }
}

private class AmbientFillNode(var color: Color, var shape: Shape, var line: Color, var opaque: Boolean) : Modifier.Node(), DrawModifierNode, CompositionLocalConsumerModifierNode {
    private var lastSize = Size.Unspecified
    private var direction: LayoutDirection? = null
    private var fill: Outline? = null
    private var rim: Outline? = null

    fun forget() {
        fill = null
        rim = null
    }

    override fun ContentDrawScope.draw() {
        val d = currentValueOf(LocalAmbient).dim
        if (lastSize != size || direction != layoutDirection) {
            lastSize = size
            direction = layoutDirection
            forget()
        }
        if (opaque && d > 0f) {
            val o = fill ?: shape.createOutline(size, layoutDirection, this).also { fill = it }
            drawOutline(o, RmngColors.Bg, alpha = d)
        }
        if (d < 1f) {
            val o = fill ?: shape.createOutline(size, layoutDirection, this).also { fill = it }
            drawOutline(o, color, alpha = 1f - d)
        }
        if (d > 0f) {
            val w = AMBIENT_LINE.toPx()
            val inner = Size((size.width - w).coerceAtLeast(0f), (size.height - w).coerceAtLeast(0f))
            val o = rim ?: shape.createOutline(inner, layoutDirection, this).also { rim = it }
            translate(w / 2f, w / 2f) { drawOutline(o, line, alpha = d, style = Stroke(w)) }
        }
        drawContent()
    }
}

/**
 * A container painter of [color], as ColorPainter draws it, that fades out in ambient: pair it
 * with [border].
 */
class AmbientColorPainter(val color: Color, private val ambient: Ambient) : Painter() {
    private var alpha = 1f
    private var filter: ColorFilter? = null

    override val intrinsicSize: Size get() = Size.Unspecified

    override fun applyAlpha(alpha: Float): Boolean {
        this.alpha = alpha
        return true
    }

    override fun applyColorFilter(colorFilter: ColorFilter?): Boolean {
        filter = colorFilter
        return true
    }

    override fun DrawScope.onDraw() {
        val shown = 1f - ambient.dim
        if (shown > 0f) drawRect(color, alpha = alpha * shown, colorFilter = filter)
    }
}

/** [colors] with no container in ambient: pair it with [border]. */
fun Ambient.colors(colors: ButtonColors): ButtonColors =
    if (active) colors.copy(containerColor = Color.Transparent, disabledContainerColor = Color.Transparent) else colors

/** [colors] with no container in ambient: pair it with [border]. */
fun Ambient.colors(colors: CardColors): CardColors =
    if (active) colors.copy(containerColor = Color.Transparent) else colors

/** The outline that stands in for a container of [fill] in ambient, or [interactive] (none by default) otherwise. */
fun Ambient.border(fill: Color, interactive: BorderStroke? = null): BorderStroke? =
    if (active) BorderStroke(AMBIENT_LINE, AmbientInk.line(fill)) else interactive

/** True in ambient and until the wake ends. It changes twice per ambient period, not every frame. */
@Composable
fun rememberDimmed(): Boolean {
    val ambient = LocalAmbient.current
    val dimmed by remember(ambient) { derivedStateOf { ambient.dim > 0f } }
    return dimmed
}

/** Hides what this modifies in ambient, and fades it back in over the wake: the controls at the edge. */
fun Modifier.hiddenInAmbient(ambient: Ambient): Modifier = graphicsLayer { alpha = 1f - ambient.dim }

/** [style] drawn as an outline [width] px wide. */
fun TextStyle.outlined(width: Float): TextStyle = copy(drawStyle = Stroke(width))

/** A big numeral's [style]: in ambient an [AMBIENT_NUMERAL] outline, as the watch face draws its time. */
@Composable
fun ambientNumeral(style: TextStyle): TextStyle {
    val width = with(LocalDensity.current) { AMBIENT_NUMERAL.toPx() }
    return if (LocalAmbient.current.active) style.outlined(width) else style
}

/** A big numeral's outline in ambient. */
val AMBIENT_NUMERAL: Dp = 1.5.dp
