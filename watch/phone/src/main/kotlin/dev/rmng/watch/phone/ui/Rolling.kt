package dev.rmng.watch.phone.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.IntOffset

/**
 * A number whose digits roll to a new value, each in its own slot: up when the value grows,
 * down when it shrinks (`snappy`). [value] null shows a dash.
 */
@Composable
fun RollingNumber(value: Int?, modifier: Modifier = Modifier, style: TextStyle = LocalTextStyle.current, color: Color = Color.Unspecified) {
    val reduce = LocalReduceMotion.current
    val previous = remember { IntArray(1).also { it[0] = value ?: 0 } }
    val up = (value ?: 0) >= previous[0]
    SideEffect { previous[0] = value ?: 0 }
    val text = value?.toString() ?: "-"
    val tabular = style.merge(TextStyle(fontFeatureSettings = "tnum"))
    Row(modifier) {
        // Keyed from the right, so 9 to 10 adds a slot on the left and the ones roll.
        val width = text.length
        for (i in 0 until width) {
            val fromRight = width - 1 - i
            key(fromRight) {
                AnimatedContent(
                    targetState = text[i],
                    modifier = Modifier.clipToBounds(),
                    transitionSpec = { roll(up, reduce) },
                    label = "digit",
                ) { ch ->
                    Text(ch.toString(), style = tabular, color = color)
                }
            }
        }
    }
}

private fun roll(up: Boolean, reduce: Boolean): ContentTransform {
    if (reduce) return fadeIn(tween(Motion.MICRO_MS)) togetherWith fadeOut(tween(Motion.MICRO_MS))
    val spec = Motion.snappy<IntOffset>()
    val enter = slideInVertically(spec) { h -> if (up) h else -h } + fadeIn(tween(Motion.SHORT_MS))
    val exit = slideOutVertically(spec) { h -> if (up) -h else h } + fadeOut(tween(Motion.SHORT_MS))
    return ContentTransform(enter, exit, sizeTransform = SizeTransform(clip = true))
}
