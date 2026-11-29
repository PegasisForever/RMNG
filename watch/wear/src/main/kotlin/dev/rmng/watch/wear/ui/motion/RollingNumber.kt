package dev.rmng.watch.wear.ui.motion

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.rmng.watch.wear.ui.theme.lineBox
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.graphics.ColorProducer
import kotlin.math.abs

/**
 * An integer whose digits roll like a slot machine when it changes: inside its slot each changed
 * digit slides out and its new value slides in, up when the number grew and down when it
 * shrank, on the [Motion.SNAPPY_DAMPING] spring. A digit that appears or goes (9 to 10) expands or folds in.
 *
 * Use a [style] with tabular figures so digits keep their width.
 */
@Composable
fun RollingNumber(
    value: Int,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    description: String = value.toString(),
) = RollingNumber(value, style, { color }, modifier, description)

/**
 * [RollingNumber] with a color read at draw time, for a color that animates: pass a lambda
 * that reads the animated state, and the digits redraw without recomposing.
 */
@Composable
fun RollingNumber(
    value: Int,
    style: TextStyle,
    color: ColorProducer,
    modifier: Modifier = Modifier,
    description: String = value.toString(),
) {
    val motion = LocalMotion.current
    var previous by remember { mutableIntStateOf(value) }
    var direction by remember { mutableIntStateOf(1) }
    if (value != previous) {
        direction = if (value > previous) 1 else -1
        previous = value
    }
    val digits = abs(value.toLong()).toString()
    val negative = value < 0
    if (digits.length > MAX_DIGITS) {
        BasicText(value.toString(), style = style, color = color, modifier = modifier)
        return
    }
    // Slots are keyed from the right: the ones digit is slot 0 whatever the length.
    val maxSlots = maxOf(digits.length, 1)
    Row(modifier.clearAndSetSemantics { contentDescription = description }, verticalAlignment = Alignment.CenterVertically) {
        if (negative) BasicText("-", style = style, color = color)
        for (slot in MAX_DIGITS - 1 downTo 0) {
            key(slot) {
                val visible = slot < maxSlots
                val digit = if (visible) digits[digits.length - 1 - slot] else '0'
                AnimatedVisibility(
                    visible = visible,
                    enter = expandHorizontally(motion.snappy(), expandFrom = Alignment.End) + fadeIn(motion.enter(Motion.SHORT_MS)),
                    exit = shrinkHorizontally(motion.snappy(), shrinkTowards = Alignment.End) + fadeOut(motion.exit(Motion.MICRO_MS)),
                ) {
                    DigitSlot(digit, direction, style, color)
                }
            }
        }
    }
}

/** One digit position. The old and the new digit share the slot while the roll runs. */
@Composable
private fun DigitSlot(digit: Char, direction: Int, style: TextStyle, color: ColorProducer) {
    val motion = LocalMotion.current
    var shown by remember { mutableStateOf(digit) }
    var leaving by remember { mutableStateOf<Char?>(null) }
    var dir by remember { mutableIntStateOf(direction) }
    val progress = remember { Animatable(1f) }
    if (digit != shown) {
        leaving = shown
        shown = digit
        dir = direction
    }
    LaunchedEffect(shown) {
        if (leaving == null) return@LaunchedEffect
        progress.snapTo(0f)
        progress.animateTo(1f, motion.snappy())
        leaving = null
    }
    // The slot is one line box tall (Main.dc.html's 1 em window): the roll moves one line.
    Box(Modifier.lineBox(style).clipToBounds(), contentAlignment = Alignment.Center) {
        val out = leaving
        if (out != null) {
            BasicText(
                out.toString(),
                style = style,
                color = color,
                modifier = Modifier.graphicsLayer {
                    translationY = -dir * size.height * progress.value
                },
            )
        }
        BasicText(
            shown.toString(),
            style = style,
            color = color,
            modifier = Modifier.graphicsLayer {
                translationY = dir * size.height * (1f - progress.value)
            },
        )
    }
}

private const val MAX_DIGITS = 4
