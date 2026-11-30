package dev.rmng.watch.wear.ui.motion

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import dev.rmng.watch.wear.ui.theme.RmngColors
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.delay

/**
 * Remembers which rows of a live list have played their entrance and which texts have typed
 * out, so each plays once, the first time it shows, and never again when the row scrolls
 * back into view or the screen recomposes. A screen that opens again on the same thread
 * starts from the rows it already showed ([played]).
 */
@Stable
class Arrivals {
    private val entered = HashSet<String>()
    private val typed = HashSet<String>()
    private val marked = HashSet<String>()
    private var order = 0

    /** True once for a [fresh] row that has not entered yet: it slides in. */
    fun enters(key: String, fresh: Boolean): Boolean = fresh && entered.add(key)

    /** The stagger slot of a row entering now. Rows entering in one burst follow one another. */
    fun slot(): Int = order++

    /** Back to slot 0: the burst is over. */
    fun settle() {
        order = 0
    }

    /** True while a [fresh] text has not finished typing. */
    fun types(key: String, fresh: Boolean): Boolean = fresh && key !in typed

    fun typed(key: String) {
        typed += key
    }

    /** Records [keys] as entered and typed without playing anything: they already played on an earlier screen. */
    fun played(keys: Collection<String>) {
        entered += keys
        typed += keys
    }

    /** True once for a delivery mark seen changing on screen: the check draws and buzzes once. */
    fun marks(key: String): Boolean = marked.add(key)

    /** Records [key] as marked without playing anything: it was already done when first shown. */
    fun seen(key: String) {
        marked += key
    }
}

/**
 * The entrance of a new transcript row (Session.dc.html `.in`): it rises 12 dp and fades in,
 * on the [MotionSpec.settle] spring, after [slot] stagger steps.
 */
@Composable
fun rememberArrival(enters: Boolean, slot: Int): Animatable<Float, *> {
    val motion = LocalMotion.current
    val p = remember { Animatable(if (enters) 0f else 1f) }
    LaunchedEffect(Unit) {
        if (p.value < 1f) {
            delay(motion.stagger(slot).toLong())
            p.animateTo(1f, motion.settle(visibilityThreshold = 0.001f))
        }
    }
    return p
}

/** Applies [rememberArrival]: up from 12 dp below, fading in over the first part of the rise. */
fun Modifier.arrival(p: Animatable<Float, *>, motion: MotionSpec = MotionSpec.Full): Modifier = graphicsLayer {
    val v = p.value
    if (v >= 1f) return@graphicsLayer
    translationY = (1f - v) * motion.travel(12.dp.toPx())
    // Never exactly 0 while it waits its turn: a layer first drawn fully transparent may keep
    // no content to show when it fades in.
    alpha = (v * 1.4f).coerceIn(FAINTEST, 1f)
}

/** The faintest alpha a layer that fades in starts at, so its content is drawn and kept. */
const val FAINTEST = 0.004f

/**
 * The failure shake: [Motion.SHAKE_CYCLES] cycles of 6 dp that die out over
 * [Motion.SHAKE_MS]. [p] runs 0 to 1 once per shake.
 */
fun Modifier.shake(p: () -> Float): Modifier = graphicsLayer {
    val v = p()
    if (v <= 0f || v >= 1f) return@graphicsLayer
    translationX = sin(v * Motion.SHAKE_CYCLES * 2f * PI.toFloat()) * 6.dp.toPx() * (1f - v)
}

/**
 * The read aloud glyph: bars that bounce at their own pace while [playing], and lie low
 * when not. Read in the draw phase only.
 */
@Composable
fun Equalizer(
    playing: Boolean,
    modifier: Modifier = Modifier,
    color: Color = RmngColors.OnSurface,
    size: Dp = 18.dp,
    clock: LiveClock = currentLiveClock(),
) {
    val motion = LocalMotion.current
    val onState = animateFloatAsState(if (playing) 1f else 0f, motion.timed(Motion.MEDIUM_MS), label = "equalizer")
    val on by onState
    val moving by remember { derivedStateOf { onState.value > 0f } }
    KeepTicking(clock, moving)
    Canvas(modifier.size(size).clearAndSetSemantics { }) {
        val n = BARS.size
        val gap = this.size.width * 0.12f
        val w = (this.size.width - gap * (n - 1)) / n
        for (i in 0 until n) {
            val (period, offset, rest) = BARS[i]
            val wave = if (clock.animating && on > 0f) clock.wave(period, offset) else 0.6f
            val h = this.size.height * lerp(rest, lerp(0.28f, 1f, wave), on)
            drawRoundRect(
                color,
                topLeft = Offset(i * (w + gap), (this.size.height - h) / 2f),
                size = Size(w, h),
                cornerRadius = CornerRadius(w / 2f),
            )
        }
    }
}

/** Period, phase and resting height of each bar: uneven, so it reads as a voice, not a meter. */
private val BARS = listOf(
    Triple(520, 0, 0.34f),
    Triple(680, 260, 0.56f),
    Triple(440, 120, 0.42f),
    Triple(600, 380, 0.28f),
)
