package dev.rmng.watch.wear.ui.motion

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import dev.rmng.watch.wear.core.RevealPlan
import dev.rmng.watch.wear.core.Words
import dev.rmng.watch.wear.ui.theme.RmngColors
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/**
 * Agent text that can type itself out and be read aloud with a karaoke highlight.
 *
 * - [reveal]: a fast typewriter in whole words (DESIGN.md, live transcript): each word fades
 *   in and rises 4 dp in reading order, the whole block in about 400 ms ([RevealPlan]), after
 *   [startDelayMs]. A tap skips to the end. [onRevealed] runs when it is done. Pass it only
 *   for new text, never for backfill.
 * - [spokenWord]: the index (in [Words.spans]) of the word TextToSpeech is saying, -1 when
 *   this text is not being read. The words already said are bright and the rest dim, a soft
 *   pill glides from word to word, and the bright fill sweeps through the current word.
 *
 * The text lays out once, at its final size, so nothing reflows while it animates. Both
 * effects draw from that layout in the draw phase.
 */
@Composable
fun RevealText(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    reveal: Boolean = false,
    onRevealed: () -> Unit = {},
    spokenWord: Int = -1,
    highlight: Color = RmngColors.Work,
    maxLines: Int = Int.MAX_VALUE,
    startDelayMs: Int = 0,
) {
    val motion = LocalMotion.current
    val spans = remember(text) { Words.spans(text) }
    val plan = remember(spans.size) { RevealPlan.of(spans.size) }
    val total = plan.totalMs.toFloat()
    val time = remember(text) { Animatable(if (reveal && !motion.reduced) 0f else total) }
    val done by rememberUpdatedState(onRevealed)
    LaunchedEffect(text, reveal) {
        if (!reveal) return@LaunchedEffect
        if (time.value <= 0f && startDelayMs > 0) kotlinx.coroutines.delay(startDelayMs.toLong())
        if (time.value < total) time.animateTo(total, tween(plan.totalMs - time.value.toInt(), easing = LinearEasing))
        done()
    }
    val scope = rememberCoroutineScope()
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }

    // Karaoke: the lit word, a pill that glides to it, and a fill that sweeps through it.
    var lit by remember { mutableIntStateOf(-1) }
    if (spokenWord >= 0) lit = spokenWord.coerceAtMost(spans.lastIndex)
    val karaoke by animateFloatAsState(if (spokenWord >= 0) 1f else 0f, motion.timed(Motion.SHORT_MS), label = "karaoke")
    val pill = remember { Animatable(Rect.Zero, Rect.VectorConverter) }
    val sweep = remember { Animatable(1f) }
    val words by rememberUpdatedState(spans)
    // The layout is read in the effect, not as its key: a key read would compose each new row twice.
    LaunchedEffect(lit) {
        val word = lit
        if (word < 0) return@LaunchedEffect
        snapshotFlow { layout }.filterNotNull().collectLatest { l ->
            val span = words.getOrNull(word) ?: return@collectLatest
            val target = wordRect(l, words, word) ?: return@collectLatest
            val sameLine = pill.value != Rect.Zero && kotlin.math.abs(pill.value.center.y - target.center.y) < 2f
            launch { if (sameLine && !motion.reduced) pill.animateTo(target, motion.snappy()) else pill.snapTo(target) }
            if (motion.reduced) {
                sweep.snapTo(1f)
            } else {
                sweep.snapTo(0f)
                // About how long a voice takes over a word of this length.
                val ms = ((span.last - span.first + 1) * 62).coerceIn(160, 520)
                sweep.animateTo(1f, tween(ms, easing = LinearEasing))
            }
        }
    }

    // Read through a derived state: the reveal changes [time] every frame, this only twice.
    val revealing by remember(time, total) { derivedStateOf { time.value < total } }
    val tap = remember { MutableInteractionSource() }
    BasicText(
        text,
        style = style,
        color = { color },
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = { layout = it },
        modifier = modifier
            .then(
                if (revealing) Modifier.clickable(interactionSource = tap, indication = null) { scope.launch { time.snapTo(total) } } else Modifier,
            )
            .drawWithContent {
                val l = layout
                val t = time.value
                when {
                    l == null -> drawContent()
                    t < total -> drawTyping(l, spans, plan, t, color)
                    karaoke > 0f && lit >= 0 -> drawKaraoke(l, spans, lit, karaoke, pill.value, sweep.value, color, highlight)
                    else -> drawContent()
                }
            },
    )
}

/** The bounds of word [i] on its first line, padded a little for glyph overhang. */
private fun wordRect(l: TextLayoutResult, spans: List<IntRange>, i: Int): Rect? {
    val r = spans.getOrNull(i) ?: return null
    if (r.first >= l.layoutInput.text.length) return null
    val line = l.getLineForOffset(r.first)
    val endLine = l.getLineForOffset(r.last)
    val left = l.getHorizontalPosition(r.first, true)
    val right = if (endLine == line) l.getHorizontalPosition(r.last + 1, true) else l.getLineRight(line)
    return Rect(minOf(left, right), l.getLineTop(line), maxOf(left, right), l.getLineBottom(line))
}

/** The region of the text before [offset] in reading order: the lines above, and the line of [offset] up to [x]. */
private fun before(l: TextLayoutResult, offset: Int, x: Float, width: Float): Path {
    val p = Path()
    val line = l.getLineForOffset(offset)
    val top = l.getLineTop(line)
    if (top > 0f) p.addRect(Rect(0f, 0f, width, top))
    p.addRect(Rect(0f, top, x, l.getLineBottom(line)))
    return p
}

private fun ContentDrawScope.drawTyping(l: TextLayoutResult, spans: List<IntRange>, plan: RevealPlan, t: Float, color: Color) {
    val settled = plan.settled(t)
    val pad = 1.dp.toPx()
    if (settled > 0) {
        val last = spans[settled - 1]
        val x = l.getHorizontalPosition(last.last + 1, true) + pad
        clipPath(before(l, last.last, x, size.width)) { drawText(l, color = color) }
    }
    val rise = 4.dp.toPx()
    for (i in settled until spans.size) {
        val p = plan.progress(i, t)
        if (p <= 0f) break
        val rect = wordRect(l, spans, i) ?: continue
        val a = Motion.EmphasizedDecelerate.transform(p)
        clipRect(rect.left - pad, rect.top, rect.right + pad, rect.bottom) {
            translate(0f, (1f - a) * rise) { drawText(l, color = color, alpha = a) }
        }
    }
}

private fun ContentDrawScope.drawKaraoke(
    l: TextLayoutResult,
    spans: List<IntRange>,
    word: Int,
    k: Float,
    pill: Rect,
    sweep: Float,
    color: Color,
    highlight: Color,
) {
    val rect = wordRect(l, spans, word) ?: return drawContent()
    // The pill behind the word being said.
    if (pill != Rect.Zero) {
        val hx = 3.dp.toPx()
        drawRoundRect(
            highlight.copy(alpha = 0.30f * k),
            topLeft = Offset(pill.left - hx, pill.top + 1.dp.toPx()),
            size = androidx.compose.ui.geometry.Size(pill.width + hx * 2, pill.height - 2.dp.toPx()),
            cornerRadius = CornerRadius(6.dp.toPx()),
        )
    }
    // Everything dim, then the words already said bright, then the fill through this one.
    drawText(l, color = color, alpha = lerp(1f, 0.42f, k))
    val start = spans[word].first
    clipPath(before(l, start, rect.left, size.width)) { drawText(l, color = color) }
    val x = rect.left + (rect.right - rect.left) * sweep.coerceIn(0f, 1f)
    clipRect(rect.left - 1f, rect.top, x + 1f, rect.bottom) {
        drawText(l, color = lerp(color, RmngColors.WorkHi, k))
    }
}
