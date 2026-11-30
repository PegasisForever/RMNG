package dev.rmng.watch.wear.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.text.TextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.ScrollIndicatorDefaults
import androidx.compose.animation.core.snap
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeSource
import androidx.wear.compose.material3.TimeText
import androidx.wear.compose.material3.TimeTextDefaults
import androidx.wear.compose.material3.timeTextCurvedText
import androidx.wear.compose.foundation.CurvedTextStyle
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.rmng.watch.wear.core.Dot
import dev.rmng.watch.wear.core.SessionDot
import dev.rmng.watch.wear.ui.motion.AnimatedStatusDot
import dev.rmng.watch.wear.ui.motion.DotState
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngType
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import dev.rmng.watch.wear.ui.motion.AMBIENT_EDGE_PX
import dev.rmng.watch.wear.ui.motion.AmbientTimeSource
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.hiddenInAmbient
import kotlinx.coroutines.delay

/** Status colors shared by the fleet, the sessions and the tile: the [RmngColors] state colors. */
object StatusColors {
    val Unread = RmngColors.Attn
    val Working = RmngColors.Work
    val Idle = RmngColors.Idle
    val Offline = RmngColors.Off
    val Unknown = RmngColors.Wait
    val Waiting = RmngColors.Wait

    fun of(dot: Dot): Color = DotState.of(dot).color

    fun of(dot: SessionDot): Color = DotState.of(dot).color
}

/** A filled dot, or a ring when [hollow]. Still: for places that must not move. */
@Composable
fun StatusDot(color: Color, modifier: Modifier = Modifier, hollow: Boolean = false, size: Dp = 12.dp) {
    Canvas(modifier.size(size)) {
        val r = this.size.minDimension / 2f
        if (hollow) {
            val w = 2.dp.toPx()
            drawCircle(color, radius = r - w / 2f, center = Offset(r, r), style = Stroke(width = w))
        } else {
            drawCircle(color, radius = r, center = Offset(r, r))
        }
    }
}

@Composable
fun DotIcon(dot: Dot, modifier: Modifier = Modifier) = AnimatedStatusDot(DotState.of(dot), modifier)

@Composable
fun SessionDotIcon(dot: SessionDot, modifier: Modifier = Modifier) = AnimatedStatusDot(DotState.of(dot), modifier)

@Composable
fun BoxScope.ButtonIcon(icon: ImageVector, description: String?) =
    Icon(icon, contentDescription = description, modifier = Modifier.size(24.dp).align(Alignment.Center))

/**
 * Text whose [color] animates: the lambda is read at draw time, so a color crossfade redraws
 * the text without recomposing it.
 */
@Composable
fun TintedText(
    text: String,
    style: TextStyle,
    color: ColorProducer,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    textAlign: TextAlign? = null,
) {
    BasicText(
        text,
        modifier = modifier,
        style = if (textAlign != null) style.copy(textAlign = textAlign) else style,
        color = color,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * A command line (`t-code`, Google Sans Code): the gear, drawn as an icon because the code
 * font has none, then the command, wrapping as one text. [color] is read at draw time.
 */
@Composable
fun CommandLine(text: String, color: ColorProducer, modifier: Modifier = Modifier, maxLines: Int = 2) {
    val annotated = remember(text) {
        buildAnnotatedString {
            appendInlineContent(GEAR_ID, "⚙")
            append(' ')
            append(text)
        }
    }
    val gear = rememberVectorPainter(Icons.Settings)
    val inline = remember(gear, color) {
        mapOf(
            GEAR_ID to InlineTextContent(Placeholder(GEAR_SIZE, GEAR_SIZE, PlaceholderVerticalAlign.TextCenter)) {
                Box(
                    Modifier.fillMaxSize().drawBehind {
                        with(gear) { draw(size, colorFilter = ColorFilter.tint(color())) }
                    },
                )
            },
        )
    }
    BasicText(
        annotated,
        modifier = modifier,
        style = RmngType.Code,
        color = color,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        inlineContent = inline,
    )
}

private const val GEAR_ID = "gear"
private val GEAR_SIZE = 13.sp

/** A fixed clock for screenshot tests and previews. Null in the app: the system time shows. */
val LocalTimeSource = staticCompositionLocalOf<TimeSource?> { null }

/**
 * The curved time at the top (`t-arc`, `arcMedium`, in `--on-surface-var`), [top] in from the
 * bezel. Main.dc.html sets its baseline 37 dp in from the edge, inside the fleet ring.
 *
 * In ambient it changes on the ambient tick, and keeps [AMBIENT_EDGE_PX] in from the bezel.
 */
@Composable
fun RmngTimeText(top: Dp = 2.dp) {
    val ambient = LocalAmbient.current
    val format = TimeTextDefaults.timeFormat()
    val source = LocalTimeSource.current ?: if (ambient.active) {
        remember(ambient, format) { AmbientTimeSource(ambient, format, System::currentTimeMillis) }
    } else {
        TimeTextDefaults.rememberTimeSource(format)
    }
    val edge = with(LocalDensity.current) { AMBIENT_EDGE_PX.toDp() }
    TimeText(
        timeSource = source,
        contentPadding = PaddingValues(top = if (ambient.active) maxOf(top, edge) else top),
    ) { time -> timeTextCurvedText(time, TimeStyle) }
}

private val TimeStyle = CurvedTextStyle(color = RmngColors.OnSurfaceVar)

/**
 * Fades what is drawn under it out at a circle around the screen's center (TOKENS.md, "lens"):
 * opaque to [opaque] from the center, clear from [clear] on. A list that scrolls inside a ring
 * passes into black there, never over the ring.
 */
fun Modifier.lens(opaque: Dp, clear: Dp): Modifier = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val r = clear.toPx()
        if (r <= 0f) return@drawWithContent
        drawRect(
            Brush.radialGradient(
                0f to RmngColors.Bg,
                (opaque.toPx() / r).coerceIn(0f, 1f) to RmngColors.Bg,
                1f to RmngColors.Bg.copy(alpha = 0f),
                center = Offset(size.width / 2f, size.height / 2f),
                radius = r,
            ),
            blendMode = BlendMode.DstIn,
        )
    }

/**
 * The list screen every page uses: [ScreenScaffold] with a [TransformingLazyColumn], which
 * scrolls with the crown and morphs items at the round screen's edges.
 */
@Composable
fun ListScreen(
    state: TransformingLazyColumnState = rememberTransformingLazyColumnState(),
    edgeButton: (@Composable BoxScope.() -> Unit)? = null,
    content: TransformingLazyColumnScope.(TransformationSpec) -> Unit,
) {
    val spec = rememberTransformationSpec()
    val crown = rememberCardCrown(state)
    if (edgeButton != null) {
        ScreenScaffold(scrollState = state, edgeButton = edgeButton, scrollIndicator = { ListScrollIndicator(state) }) { padding ->
            TransformingLazyColumn(state = state, modifier = crown.modifier, contentPadding = padding, rotaryScrollableBehavior = crown.behavior) { content(spec) }
        }
    } else {
        ScreenScaffold(scrollState = state, scrollIndicator = { ListScrollIndicator(state) }) { padding ->
            TransformingLazyColumn(state = state, modifier = crown.modifier, contentPadding = padding, rotaryScrollableBehavior = crown.behavior) { content(spec) }
        }
    }
}

/**
 * The scroll indicator of a list in a [ScreenScaffold]. ScrollIndicator's default direction
 * reads `state.layoutInfo` in composition, and layoutInfo changes on every measure, so the
 * indicator would recompose on every scroll frame. No list here lays out in reverse. It hides
 * in ambient: it sits at the bezel.
 */
@Composable
fun ListScrollIndicator(state: TransformingLazyColumnState) {
    ScrollIndicator(
        state,
        modifier = Modifier.hiddenInAmbient(LocalAmbient.current),
        reverseDirection = false,
        // In ambient a list that changes on a tick moves the indicator in one frame.
        positionAnimationSpec = if (LocalMotion.current.instant) snap() else ScrollIndicatorDefaults.PositionAnimationSpec,
    )
}

/**
 * The wall clock in ms, read again every [periodMs], so an age shown from it ("40 s", "4 min")
 * is at most that stale. Between reads it holds still, and a card that shows it skips
 * recomposition when nothing else about it changed. In ambient it is read in the frame of each
 * ambient tick only, and again as the screen wakes.
 */
@Composable
fun rememberNow(periodMs: Long = NOW_PERIOD_MS, clock: () -> Long = System::currentTimeMillis): Long {
    val read by rememberUpdatedState(clock)
    val ambient = LocalAmbient.current
    // A new read as the screen wakes, so its first frame does not draw the age from before ambient.
    var now by remember(ambient.active) { mutableLongStateOf(read()) }
    if (ambient.active) return remember(ambient.ticks) { read() }
    LaunchedEffect(periodMs) {
        while (true) {
            delay(periodMs)
            now = read()
        }
    }
    return now
}

/** How often [rememberNow] reads the clock. */
const val NOW_PERIOD_MS = 15_000L

/**
 * The side margin of a list's rows and cards: Main.dc.html's rows are 176 dp of the 228 dp
 * screen, 26 dp in from each side, and scale with the screen.
 */
@Composable
fun rowSide(): Dp = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() } * (26f / 228f)

/** Full width, with the list's morph applied. */
fun Modifier.listItem(scope: TransformingLazyColumnItemScope, spec: TransformationSpec): Modifier =
    fillMaxWidth().transformedHeight(scope, spec)

@Composable
fun TransformingLazyColumnItemScope.surface(spec: TransformationSpec): SurfaceTransformation = SurfaceTransformation(spec)

/** A centered screen title (`t-title-l`). */
@Composable
fun TransformingLazyColumnItemScope.Title(text: String, spec: TransformationSpec) {
    ListHeader(modifier = Modifier.listItem(this, spec), transformation = surface(spec)) {
        Text(text, style = RmngType.TitleL, color = RmngColors.OnSurface, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
    }
}

/** A small centered line (`t-label-s`): a status, a notice or an error. */
@Composable
fun TransformingLazyColumnItemScope.InfoLine(text: String, spec: TransformationSpec, color: Color = RmngColors.OnSurfaceVar, maxLines: Int = 3) {
    Column(Modifier.listItem(this, spec).padding(horizontal = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text,
            style = RmngType.LabelS,
            color = color,
            textAlign = TextAlign.Center,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
