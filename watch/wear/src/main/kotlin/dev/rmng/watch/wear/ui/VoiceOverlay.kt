package dev.rmng.watch.wear.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.ui.unit.DpSize
import androidx.wear.compose.foundation.CurvedLayout
import androidx.wear.compose.foundation.CurvedModifier
import androidx.wear.compose.foundation.CurvedTextStyle
import androidx.wear.compose.foundation.curvedRow
import androidx.wear.compose.foundation.padding
import androidx.wear.compose.foundation.sizeIn
import androidx.wear.compose.material3.curvedText
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import dev.rmng.watch.wear.core.Pinch
import dev.rmng.watch.wear.core.VoicePinch
import dev.rmng.watch.wear.io.Hearing
import dev.rmng.watch.wear.io.OrbRequest
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.OrbMode
import dev.rmng.watch.wear.ui.motion.OrbTint
import dev.rmng.watch.wear.ui.motion.PressHaptic
import dev.rmng.watch.wear.ui.motion.VoiceOrb
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.ambientFill
import dev.rmng.watch.wear.ui.motion.currentLiveClock
import dev.rmng.watch.wear.ui.theme.AmbientInk
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngType
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** How far the voice orb covers its screen, 0 to 1: the screen underneath sinks back by it. */
@Stable
class OrbStage {
    val open = Animatable(0f)

    /** For the screen under the orb: dims and sinks to 94% as the orb opens. */
    fun Modifier.under(): Modifier = graphicsLayer {
        val c = open.value.coerceIn(0f, 1f)
        if (c <= 0f) return@graphicsLayer
        alpha = 1f - 0.6f * c
        scaleX = 1f - 0.06f * c
        scaleY = 1f - 0.06f * c
    }
}

/**
 * The voice orb screen (Voice.dc.html): opened from the Speak button, which morphs from its
 * pill into the orb's circle on the settle spring while the screen sinks back. The orb
 * listens; the words appear under it as they are heard, each fading in, rising 4 dp and
 * coming into focus, the newest in the tint. Cancel shrinks the orb back into the button.
 *
 * When the final words arrive, [onHeard] gets them with the orb's bounds, so the screen can
 * fly them into the thread as a bubble, and the overlay clears. A miss turns the orb grey and
 * offers Retry and the keyboard.
 *
 * [level] is the raw voice level, which changes many times a second. The overlay smooths it on
 * a spring outside composition, so only the orb's drawing follows it.
 *
 * While [pinch] allows it, a double pinch presses Send now once words show, or Try again after
 * a miss ([Pinch.voice]). The orb "Interrupt and speak" opened never takes it.
 */
@Composable
fun VoiceOverlay(
    request: OrbRequest,
    title: String,
    hearing: Hearing,
    level: () -> Float,
    stage: OrbStage,
    onStart: () -> Unit,
    onFinish: () -> Unit,
    onRetry: () -> Unit,
    onKeyboard: () -> Unit,
    onCancel: () -> Unit,
    onHeard: (text: String, orb: Rect) -> Unit,
    onClosed: () -> Unit,
    modifier: Modifier = Modifier,
    pinch: Boolean = false,
) {
    val motion = LocalMotion.current
    val haptics = LocalHaptics.current
    val clock = currentLiveClock()
    val tint = if (request.now) OrbTint.INTERRUPT else OrbTint.SPEAK
    val scope = rememberCoroutineScope()
    var leaving by remember { mutableStateOf<Leave?>(null) }
    var root by remember { mutableStateOf(Rect.Zero) }
    val heard by rememberUpdatedState(onHeard)
    // The orb hands over to the flying bubble: it fades over a few frames, under the bubble.
    val orbLeft = remember { Animatable(1f) }
    val closed by rememberUpdatedState(onClosed)
    val density = LocalDensity.current
    // Voice.dc.html: a 50 dp orb.
    val baseRadius = 25.dp
    val rawLevel by rememberUpdatedState(level)
    val smoothed = remember { Animatable(0f) }
    // In ambient the orb holds still, whatever the microphone hears.
    val dimmed = LocalAmbient.current.active
    LaunchedEffect(smoothed, dimmed) {
        if (dimmed) return@LaunchedEffect
        snapshotFlow { rawLevel() }.collectLatest { smoothed.animateTo(it, spring(dampingRatio = 0.7f, stiffness = 420f)) }
    }
    val heardLevel: () -> Float = { smoothed.value }

    LaunchedEffect(Unit) {
        onStart()
        stage.open.animateTo(1f, motion.settle(visibilityThreshold = 0.001f))
    }
    LaunchedEffect(hearing is Hearing.Listening) {
        if (hearing is Hearing.Listening) haptics.play(Haptic.TICK)
    }

    fun cancel() {
        if (leaving != null) return
        leaving = Leave.CANCEL
        onCancel()
        scope.launch {
            stage.open.animateTo(0f, motion.settle(visibilityThreshold = 0.001f))
            closed()
        }
    }
    BackHandler(enabled = leaving == null) { cancel() }

    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .onGloballyPositioned { root = it.boundsInRoot() }
            // Touches stop here while the orb is up.
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } },
    ) {
        val screenWidth = maxWidth
        val screenHeight = maxHeight
        val w = constraints.maxWidth.toFloat()
        val h = constraints.maxHeight.toFloat()
        val r = with(density) { baseRadius.toPx() }
        // The orb's level ring stays under the curved target's baseline: on the 41 mm screen
        // the orb and the words under it move down to clear it.
        val measurer = rememberTextMeasurer()
        val drop = remember(h, r, measurer, density) {
            with(density) {
                val ascent = measurer.measure("To", RmngType.TitleS.copy(lineHeight = TextUnit.Unspecified), maxLines = 1).firstBaseline
                val baseline = TARGET_INSET.toPx() + ascent
                val ringTop = h * ORB_Y - r * RING_REACH
                (baseline + TARGET_CLEAR.toPx() - ringTop).coerceAtLeast(0f)
            }
        }
        val dropDp = with(density) { drop.toDp() }
        val center = Offset(w / 2f, h * ORB_Y + drop)

        LaunchedEffect(hearing) {
            val h0 = hearing
            if (h0 is Hearing.Heard && leaving == null) {
                leaving = Leave.SENT
                // The close runs in the overlay's scope, not this effect's: a recognizer that
                // reports an error after its result changes `hearing`, which restarts this effect.
                scope.launch { orbLeft.animateTo(0f, tween(110)) }
                val grown = r * (1f + 0.2f * heardLevel())
                heard(h0.text, Rect(center.x - grown, center.y - grown, center.x + grown, center.y + grown).translate(root.topLeft))
                scope.launch {
                    stage.open.animateTo(0f, motion.exit(Motion.MEDIUM_MS))
                    closed()
                }
            }
        }

        // The black the screen sinks into, and the Speak button growing into the orb.
        val from = request.from?.translate(-root.left, -root.top)
        Canvas(Modifier.fillMaxSize()) {
            val p = stage.open.value
            drawRect(RmngColors.Bg, alpha = smooth(0f, 0.7f, p))
            if (leaving == Leave.SENT) return@Canvas
            val presence = smooth(0.7f, 1f, p)
            if (from != null && presence < 1f) {
                val e = p.coerceIn(0f, 1.05f)
                val left = lerp(from.left, center.x - r, e)
                val top = lerp(from.top, center.y - r, e)
                val right = lerp(from.right, center.x + r, e)
                val bottom = lerp(from.bottom, center.y + r, e)
                val corner = lerp(from.height / 2f, r, e)
                // The button's flat blue takes on the orb's light as it rounds.
                val g = e.coerceIn(0f, 1f)
                val mid = Offset((left + right) / 2f, (top + bottom) / 2f)
                drawRoundRect(
                    androidx.compose.ui.graphics.Brush.radialGradient(
                        0f to androidx.compose.ui.graphics.lerp(tint.mid, tint.light, g),
                        0.45f to tint.mid,
                        1f to androidx.compose.ui.graphics.lerp(tint.mid, tint.deep, g),
                        center = Offset(mid.x - 0.3f * (right - left) / 2f, mid.y - 0.4f * (bottom - top) / 2f),
                        radius = maxOf(right - left, bottom - top) * 0.95f,
                    ),
                    topLeft = Offset(left, top),
                    size = androidx.compose.ui.geometry.Size(right - left, bottom - top),
                    cornerRadius = CornerRadius(corner.coerceAtMost((bottom - top) / 2f)),
                    alpha = 1f - presence,
                )
            }
        }

        val mode = when (hearing) {
            is Hearing.Missed -> OrbMode.MISSED
            is Hearing.Thinking -> OrbMode.THINKING
            else -> OrbMode.LISTENING
        }
        Box(Modifier.fillMaxWidth().height(with(density) { (center.y * 2f).toDp() }).align(Alignment.TopCenter)) {
            VoiceOrb(
                level = heardLevel,
                tint = tint,
                mode = mode,
                radius = baseRadius,
                presence = { if (leaving == Leave.SENT) orbLeft.value else smooth(0.7f, 1f, stage.open.value) },
                clock = clock,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // "To <title>" curved along the top (Voice.dc.html): `t-body-m` then the target in
        // `t-title-s`, 5 dp apart, on a baseline 94 dp from the center, up to 55 degrees each side.
        val prefix = if (request.now) "Interrupt" else "To"
        val prefixStyle = remember(tint) { CurvedTextStyle(RmngType.BodyM.copy(color = tint.label)) }
        CurvedLayout(
            Modifier
                .fillMaxSize()
                .padding(TARGET_INSET)
                .graphicsLayer {
                    val a = smooth(0.4f, 1f, stage.open.value)
                    alpha = a
                    translationY = (1f - a) * 6.dp.toPx()
                }
                .semantics { contentDescription = "$prefix $title" },
            anchor = 270f,
        ) {
            curvedRow(CurvedModifier.sizeIn(maxSweepDegrees = TARGET_SWEEP)) {
                curvedText(prefix, style = prefixStyle, modifier = CurvedModifier.padding(radial = 0.dp, angular = 2.5.dp))
                curvedText(title, style = TargetStyle, overflow = TextOverflow.Ellipsis, maxSweepAngle = TARGET_SWEEP, modifier = CurvedModifier.padding(radial = 0.dp, angular = 2.5.dp))
            }
        }

        // The words, under the orb.
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .padding(top = maxHeight * WORDS_TOP + dropDp, start = WORDS_SIDE, end = WORDS_SIDE)
                .fillMaxWidth()
                .graphicsLayer {
                    // After a send the words leave at once: the bubble carries them now.
                    alpha = if (leaving == Leave.SENT) smooth(0.75f, 1f, stage.open.value) else smooth(0.5f, 1f, stage.open.value)
                },
            contentAlignment = Alignment.TopCenter,
        ) {
            when (hearing) {
                is Hearing.Missed -> Text(
                    hearing.reason,
                    style = HeardStyle,
                    color = RmngColors.OnSurface,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                )
                else -> {
                    val words = when (hearing) {
                        is Hearing.Listening -> hearing.words
                        is Hearing.Thinking -> hearing.words
                        is Hearing.Heard -> hearing.text
                        else -> ""
                    }
                    if (words.isBlank()) {
                        Text(
                            "Listening",
                            style = HeardStyle,
                            color = RmngColors.OnSurfaceVar,
                            modifier = Modifier.graphicsLayer { alpha = lerp(0.45f, 1f, clock.wave(Motion.BREATHE_MS)) },
                        )
                    } else {
                        // Two lines on the 45 mm screen; one where the dialog pair stands closer.
                        val room = screenHeight * (1f - ACTIONS_BOTTOM - WORDS_TOP) - dropDp - PAIR_SIZE - 4.dp
                        val lines = (room.value / HeardStyle.lineHeight.value).toInt().coerceIn(1, 2)
                        HeardWords(words, tint, thinking = hearing is Hearing.Thinking, width = screenWidth - WORDS_SIDE * 2, maxLines = lines)
                    }
                }
            }
        }

        // Cancel and Send now, Wear's dialog pair (Voice.dc.html): its centers 23 dp over the
        // bottom of the 60 dp Cancel. After a miss: Cancel, Keyboard and Try again.
        val missed = hearing as? Hearing.Missed
        val pinchOn = LocalPinch.current.enabled
        val pinchTo = if (!pinchOn) VoicePinch.NONE else Pinch.voice(
            interrupt = request.now,
            answers = !pinch,
            leaving = leaving != null,
            heard = (hearing as? Hearing.Listening)?.words?.isNotBlank() == true,
            canRetry = missed?.again == true,
        )
        val sendSpot = rememberPinchSpot("voice.send")
        val retrySpot = rememberPinchSpot("voice.retry")
        Row(
            Modifier.align(Alignment.BottomCenter).padding(bottom = maxHeight * ACTIONS_BOTTOM),
            horizontalArrangement = Arrangement.spacedBy(if (missed != null) 8.dp else maxWidth * PAIR_GAP),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (missed != null) {
                RoundAction(Icons.CloseLine, "Cancel", RmngColors.Surface, RmngColors.OnSurface, 0, stage, onClick = ::cancel)
                RoundAction(Icons.Keyboard, "Keyboard", RmngColors.Surface, RmngColors.OnSurface, 1, stage, onClick = {
                    cancel()
                    onKeyboard()
                })
                if (missed.again) {
                    RoundAction(
                        Icons.Refresh,
                        "Try again",
                        tint.mid,
                        if (request.now) RmngColors.OnAttnDeep else RmngColors.OnMine,
                        2,
                        stage,
                        pinch = retrySpot.takeIf { pinchTo == VoicePinch.RETRY },
                        onClick = onRetry,
                    )
                }
            } else {
                DialogAction(Icons.CloseLine, "Cancel", RmngColors.Surface, RmngColors.OnSurface, 0, stage, confirm = false, onClick = ::cancel)
                DialogAction(
                    Icons.ArrowLine,
                    "Send now",
                    if (request.now) RmngColors.Attn else RmngColors.Mine,
                    if (request.now) RmngColors.AttnDeep else RmngColors.OnMine,
                    1,
                    stage,
                    confirm = true,
                    enabled = hearing is Hearing.Listening,
                    pinch = sendSpot.takeIf { pinchTo == VoicePinch.SEND },
                    onClick = onFinish,
                )
            }
        }
    }
}

private enum class Leave { CANCEL, SENT }

/** The orb's center, as a share of the screen height: Voice.dc.html's y 106 of 456 px. */
private const val ORB_Y = 106f / 456f

/** The transcript's top and sides: y 170 px, x 28 to 428 px. */
private const val WORDS_TOP = 170f / 456f
private val WORDS_SIDE = 14.dp

/** The target's arc: its outer edge in from the bezel, and at most 110 degrees long. */
private val TARGET_INSET = 6.dp
private const val TARGET_SWEEP = 110f

/**
 * How far the orb's level ring reaches past its radius (Voice.dc.html: 122 px rings around a
 * 100 px orb), and how far under the target's baseline it stays.
 */
private const val RING_REACH = 90f / 74f
private val TARGET_CLEAR = 2.dp

private val TargetStyle = CurvedTextStyle(RmngType.TitleS.copy(color = RmngColors.OnSurface))

/** The dialog pair: 23 dp off the bottom, 3% of the screen apart (AlertDialog.kt). */
private const val ACTIONS_BOTTOM = 46f / 456f
private const val PAIR_GAP = 0.03f

private val HeardStyle = RmngType.Voice

/** The space between heard words: a space of `t-voice`. */
private val WORD_GAP = 5.dp

/** The dismiss button's height, the taller of the dialog pair. */
private val PAIR_SIZE = 60.dp

/**
 * The partial transcript, word by word (Voice.dc.html `.w`): each new word fades in, rises
 * 4 dp and sharpens from a 3 dp blur over 300 ms. A word the recognizer revises plays again.
 * The newest words show: lines fill from the end, up to [maxLines] lines [width] wide, and an
 * ellipsis leads when older words do not fit.
 */
@Composable
private fun HeardWords(text: String, tint: OrbTint, thinking: Boolean, width: Dp, maxLines: Int) {
    val all = text.trim().split(Regex("\\s+"))
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val lines = remember(text, width, maxLines, measurer) {
        val room = with(density) { width.toPx() }
        fun w(word: String) = measurer.measure(word, HeardStyle, maxLines = 1).size.width.toFloat()
        val space = w("a b") - w("ab")
        val out = ArrayDeque<ArrayDeque<Int>>()
        var lineWidth = 0f
        for (i in all.indices.reversed()) {
            val ww = w(all[i])
            val line = out.firstOrNull()
            if (line != null && lineWidth + space + ww <= room) {
                line.addFirst(i)
                lineWidth += space + ww
            } else if (out.size < maxLines) {
                out.addFirst(ArrayDeque(listOf(i)))
                lineWidth = ww
            } else {
                break
            }
        }
        out.map { it.toList() }
    }
    val first = lines.firstOrNull()?.firstOrNull() ?: 0
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.semantics { contentDescription = text },
    ) {
        lines.forEach { line ->
            Row(horizontalArrangement = Arrangement.spacedBy(WORD_GAP)) {
                line.forEach { i ->
                    key(i, all[i]) {
                        val word = if (i == first && first > 0) "…" + all[i] else all[i]
                        HeardWord(word, newest = i == all.lastIndex && !thinking, tint = tint)
                    }
                }
            }
        }
    }
}

@Composable
private fun HeardWord(word: String, newest: Boolean, tint: OrbTint) {
    val motion = LocalMotion.current
    val p = remember { Animatable(if (motion.reduced) 1f else 0f) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(300, easing = Motion.EmphasizedDecelerate)) }
    val color by animateColorAsState(if (newest) tint.word else RmngColors.OnSurface, motion.timed(Motion.MEDIUM_MS), label = "word")
    Text(
        word,
        style = HeardStyle,
        color = color,
        modifier = Modifier.graphicsLayer {
            val v = p.value
            alpha = v
            translationY = (1f - v) * 4.dp.toPx()
            val blur = (1f - v) * 3.dp.toPx()
            renderEffect = if (blur > 0.3f) BlurEffect(blur, blur, TileMode.Decal) else null
        },
    )
}

/**
 * A round button of the orb screen. It pops in after the orb lands, [index] places later, and
 * sinks while pressed. While [pinch] is set, a double pinch presses it.
 */
@Composable
private fun RoundAction(
    icon: ImageVector,
    description: String,
    container: Color,
    content: Color,
    index: Int,
    stage: OrbStage,
    enabled: Boolean = true,
    size: Dp = 52.dp,
    pinch: PinchSpot? = null,
    onClick: () -> Unit,
) {
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK, enabled)
    val pressed by press.collectIsPressedAsState()
    val ink = if (LocalAmbient.current.active) AmbientInk.on(container, content) else content
    PinchHaptics {
        Box(
            Modifier
                .size(size)
                .graphicsLayer {
                    val a = smooth(0.6f + 0.08f * index, 1f, stage.open.value)
                    val s = lerp(0.6f, 1f, a) * if (pressed) 0.92f else 1f
                    scaleX = s
                    scaleY = s
                    alpha = a * if (enabled) 1f else 0.45f
                }
                .ambientFill(container, CircleShape)
                .clickable(interactionSource = press, indication = null, enabled = enabled, onClick = onClick)
                .semantics { contentDescription = description }
                .pinch(pinch, description.lowercase(), press, onClick),
            contentAlignment = Alignment.Center,
        ) {
            if (pinch != null) {
                PinchHint(pinch, tint = ink) { Icon(icon, contentDescription = null, tint = ink, modifier = Modifier.size(size * 0.45f)) }
            } else {
                Icon(icon, contentDescription = null, tint = ink, modifier = Modifier.size(size * 0.45f))
            }
        }
    }
}

/**
 * One of Wear's AlertDialog pair (Voice.dc.html): the dismiss button, a 60 dp square with 18 dp
 * corners, or the confirm button, a 63 by 54 dp oval turned -45 degrees with its icon upright.
 * It pops in after the orb lands, [index] places later, and sinks while pressed.
 */
@Composable
private fun DialogAction(
    icon: ImageVector,
    description: String,
    container: Color,
    content: Color,
    index: Int,
    stage: OrbStage,
    confirm: Boolean,
    enabled: Boolean = true,
    pinch: PinchSpot? = null,
    onClick: () -> Unit,
) {
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK, enabled)
    val pressed by press.collectIsPressedAsState()
    val ink = if (LocalAmbient.current.active) AmbientInk.on(container, content) else content
    PinchHaptics {
        Box(
            Modifier
                .size(if (confirm) DpSize(63.dp, 54.dp) else DpSize(60.dp, 60.dp))
                .graphicsLayer {
                    val a = smooth(0.6f + 0.08f * index, 1f, stage.open.value)
                    val s = lerp(0.6f, 1f, a) * if (pressed) 0.92f else 1f
                    scaleX = s
                    scaleY = s
                    alpha = a * if (enabled) 1f else 0.45f
                    if (confirm) rotationZ = -45f
                }
                .ambientFill(container, if (confirm) OvalShape else RoundedCornerShape(18.dp))
                .clickable(interactionSource = press, indication = null, enabled = enabled, onClick = onClick)
                .semantics { contentDescription = description }
                .pinch(pinch, description.lowercase(), press, onClick),
            contentAlignment = Alignment.Center,
        ) {
            val upright = Modifier.graphicsLayer { if (confirm) rotationZ = 45f }
            val iconSize = if (confirm) 26.dp else 24.dp
            if (pinch != null) {
                // The hint stands upright in the turned oval, as the icon does.
                PinchHint(pinch, upright, tint = ink) { Icon(icon, contentDescription = null, tint = ink, modifier = Modifier.size(iconSize)) }
            } else {
                Icon(icon, contentDescription = null, tint = ink, modifier = Modifier.size(iconSize).then(upright))
            }
        }
    }
}

/** An ellipse filling its bounds: the confirm button's oval (CSS `border-radius: 50%`). */
private val OvalShape = GenericShape { size, _ -> addOval(androidx.compose.ui.geometry.Rect(0f, 0f, size.width, size.height)) }

internal fun smooth(from: Float, to: Float, x: Float): Float {
    val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}
