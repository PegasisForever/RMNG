package dev.rmng.watch.phone.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.rmng.watch.phone.AgentMark
import dev.rmng.watch.phone.AttentionText
import dev.rmng.watch.shared.Agent
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** What the connection dot shows. */
enum class Link { CONNECTED, RECONNECTING, OFF }

/**
 * The stream's connection: a breathing green dot while connected, Material 3 Expressive's
 * shape-morphing loading indicator in amber while (re)connecting, a still grey dot when off.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ConnectionDot(link: Link, modifier: Modifier = Modifier, size: Dp = 28.dp) {
    val reduce = LocalReduceMotion.current
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        AnimatedContent(
            targetState = link,
            transitionSpec = { (fadeIn(tween(Motion.SHORT_MS)) + scaleIn(Motion.snappy(), 0.6f)) togetherWith fadeOut(tween(Motion.MICRO_MS)) },
            label = "link",
        ) { state ->
            when (state) {
                Link.RECONNECTING ->
                    if (reduce) {
                        Dot(RmngColors.Wait, size * 0.42f)
                    } else {
                        LoadingIndicator(Modifier.size(size), color = RmngColors.Wait)
                    }
                Link.CONNECTED -> BreathingDot(RmngColors.Mine, size, still = reduce)
                Link.OFF -> Box(Modifier.size(size), contentAlignment = Alignment.Center) { Dot(RmngColors.Idle, size * 0.42f) }
            }
        }
    }
}

@Composable
private fun Dot(color: Color, size: Dp) {
    Box(Modifier.size(size).clip(CircleShape).background(color))
}

/** A dot with a halo that swells and fades on the `breathe` rhythm. */
@Composable
private fun BreathingDot(color: Color, size: Dp, still: Boolean) {
    val phase = if (still) {
        null
    } else {
        rememberInfiniteTransition(label = "breathe").animateFloat(
            0f,
            1f,
            infiniteRepeatable(tween(Motion.BREATHE_MS, easing = Motion.EaseInOutSine), RepeatMode.Restart),
            label = "halo",
        )
    }
    Canvas(Modifier.size(size)) {
        val core = this.size.minDimension * 0.21f
        val p = phase?.value ?: 0.5f
        // The halo grows from the dot to the box edge and fades out on the way.
        drawCircle(color.copy(alpha = 0.38f * (1f - p)), radius = core + (this.size.minDimension / 2f - core) * p)
        drawCircle(color, radius = core * (1f + 0.08f * sin(p * PI.toFloat())))
    }
}

/**
 * A watch that lights up in green when the Wearable API reports a connected watch: it pops
 * in with `bouncy` and a halo flares once. Grey and dim when none is.
 */
@Composable
fun WatchGlyph(connected: Boolean, modifier: Modifier = Modifier, size: Dp = 28.dp) {
    val reduce = LocalReduceMotion.current
    val tint = animateColorAsState(if (connected) RmngColors.Mine else RmngColors.Idle, tween(Motion.MEDIUM_MS), label = "watch")
    val pop = remember { Animatable(1f) }
    val flare = remember { Animatable(1f) }
    LaunchedEffect(connected) {
        if (!connected || reduce) return@LaunchedEffect
        flare.snapTo(0f)
        pop.snapTo(0.82f)
        coroutineScope {
            launch { pop.animateTo(1f, Motion.bouncy()) }
            launch { flare.animateTo(1f, tween(Motion.LONG_MS * 2, easing = Motion.EmphasizedDecelerate)) }
        }
    }
    Box(modifier.size(size + 12.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(size + 12.dp)) {
            val f = flare.value
            if (f < 1f) {
                drawCircle(
                    Brush.radialGradient(listOf(RmngColors.Mine.copy(alpha = 0.45f * (1f - f)), Color.Transparent)),
                    radius = this.size.minDimension / 2f * (0.6f + 0.4f * f),
                )
            }
        }
        Icon(
            Icons.Watch,
            contentDescription = if (connected) "Watch connected" else "No watch connected",
            tint = tint.value,
            modifier = Modifier
                .size(size)
                .graphicsLayer {
                    scaleX = pop.value
                    scaleY = pop.value
                },
        )
    }
}

/** An agent's mark on its round avatar, the same as the notification's sender icon. */
@Composable
fun AgentAvatar(agent: Agent?, modifier: Modifier = Modifier, size: Dp = 40.dp) {
    val mark = AgentMark.of(agent)
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(Color(mark.background)),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painterResource(mark.drawable),
            contentDescription = agent?.let { AttentionText.agentName(it) },
            modifier = Modifier.size(size * 0.56f),
            colorFilter = mark.tint?.let { ColorFilter.tint(Color(it)) },
        )
    }
}

/** The few icons the screen draws, from Material Icons (Apache 2.0) path data. */
object Icons {
    val Watch = icon("Watch", "M20,12c0,-2.54 -1.19,-4.81 -3.04,-6.27L16,0H8l-0.95,5.73C5.19,7.19 4,9.45 4,12s1.19,4.81 3.05,6.27L8,24h8l0.96,-5.73C18.81,16.81 20,14.54 20,12zM6,12c0,-3.31 2.69,-6 6,-6s6,2.69 6,6 -2.69,6 -6,6 -6,-2.69 -6,-6z")
    val Check = icon("Check", "M9,16.17L4.83,12l-1.42,1.41L9,19 21,7l-1.41,-1.41z")
    val Close = icon("Close", "M19,6.41L17.59,5 12,10.59 6.41,5 5,6.41 10.59,12 5,17.59 6.41,19 12,13.41 17.59,19 19,17.59 13.41,12z")
    val Bell = icon("Bell", "M12,22c1.1,0 2,-0.9 2,-2h-4c0,1.1 0.89,2 2,2zM18,16v-5c0,-3.07 -1.64,-5.64 -4.5,-6.32V4c0,-0.83 -0.67,-1.5 -1.5,-1.5s-1.5,0.67 -1.5,1.5v0.68C7.63,5.36 6,7.92 6,11v5l-2,2v1h16v-1l-2,-2z")
    val Refresh = icon("Refresh", "M17.65,6.35C16.2,4.9 14.21,4 12,4c-4.42,0 -7.99,3.58 -7.99,8s3.57,8 7.99,8c3.73,0 6.84,-2.55 7.73,-6h-2.08c-0.82,2.33 -3.04,4 -5.65,4 -3.31,0 -6,-2.69 -6,-6s2.69,-6 6,-6c1.66,0 3.14,0.69 4.22,1.78L13,11h7V4l-2.35,2.35z")
    val Sync = icon("Sync", "M12,4V1L8,5l4,4V6c3.31,0 6,2.69 6,6 0,1.01 -0.25,1.97 -0.7,2.8l1.46,1.46C19.54,15.03 20,13.57 20,12c0,-4.42 -3.58,-8 -8,-8zM12,18c-3.31,0 -6,-2.69 -6,-6 0,-1.01 0.25,-1.97 0.7,-2.8L5.24,7.74C4.46,8.97 4,10.43 4,12c0,4.42 3.58,8 8,8v3l4,-4 -4,-4v3z")
    val Shield = icon("Shield", "M12,1L3,5v6c0,5.55 3.84,10.74 9,12 5.16,-1.26 9,-6.45 9,-12V5l-9,-4zM10,17l-4,-4 1.41,-1.41L10,14.17l6.59,-6.59L18,9l-8,8z")
    val Wifi = icon("Wifi", "M1,9l2,2c4.97,-4.97 13.03,-4.97 18,0l2,-2C16.93,2.93 7.08,2.93 1,9zM9,17l3,3 3,-3c-1.65,-1.66 -4.34,-1.66 -6,0zM5,13l2,2c2.76,-2.76 7.24,-2.76 10,0l2,-2C15.14,9.14 8.87,9.14 5,13z")

    private fun icon(name: String, path: String): ImageVector =
        ImageVector.Builder(name = name, defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
            .addPath(pathData = addPathNodes(path), fill = SolidColor(Color.Black))
            .build()
}
