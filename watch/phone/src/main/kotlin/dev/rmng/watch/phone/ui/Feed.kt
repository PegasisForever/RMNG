package dev.rmng.watch.phone.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.rmng.watch.phone.AttentionText
import dev.rmng.watch.phone.FeedItem

/**
 * The last attention events, newest first. A new event opens a slot at its place, slides in
 * and glows rose for a moment. A clone that still wants the operator keeps a breathing rose
 * badge on its avatar, one the operator has seen since goes quiet.
 */
@Composable
fun AttentionFeed(items: List<FeedItem>, waiting: Set<String>, now: Long, modifier: Modifier = Modifier) {
    if (items.isEmpty()) {
        EmptyFeed(modifier)
        return
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items.forEachIndexed { i, item ->
            key(item.key) {
                val reduce = LocalReduceMotion.current
                val shown = remember { MutableTransitionState(reduce) }.apply { targetState = true }
                val delay = Motion.stagger(i)
                AnimatedVisibility(
                    visibleState = shown,
                    enter = expandVertically(Motion.settle<IntSize>(), expandFrom = Alignment.Top) +
                        fadeIn(tween(Motion.MEDIUM_MS, delay, Motion.EmphasizedDecelerate)) +
                        slideInVertically(Motion.settle<IntOffset>()) { -it / 3 },
                ) {
                    FeedRow(item, item.clone in waiting, fresh = now - item.at < FRESH_MS, now = now)
                }
            }
        }
    }
}

/** An event this recent glows when it comes in. Older ones, shown on opening the app, do not. */
private const val FRESH_MS = 60_000L

@Composable
private fun FeedRow(item: FeedItem, waiting: Boolean, fresh: Boolean, now: Long) {
    val reduce = LocalReduceMotion.current
    val glow = remember { Animatable(if (fresh && !reduce) 1f else 0f) }
    LaunchedEffect(Unit) { if (glow.value > 0f) glow.animateTo(0f, tween(GLOW_MS, easing = Motion.EmphasizedDecelerate)) }
    val rest = if (waiting) RmngColors.AttnDeep else MaterialTheme.colorScheme.surfaceContainer
    Row(
        Modifier
            .fillMaxWidth()
            .drawBehind {
                drawRoundRect(lerp(rest, RmngColors.AttnGlow, glow.value), cornerRadius = CornerRadius(24.dp.toPx()))
            }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box {
            AgentAvatar(item.agent, size = 40.dp)
            if (waiting) {
                AttentionBadge(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .offset(2.dp, 2.dp),
                    background = rest,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    item.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (waiting) RmngColors.OnAttnDeep else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    AttentionText.ago(item.at, now),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (waiting) RmngColors.AttnTx else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                item.text ?: if (item.offline) "Went offline" else "Stopped working",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private const val GLOW_MS = 1_400

/** The rose dot on a waiting clone's avatar, breathing as the ring's attention segments do. */
@Composable
private fun AttentionBadge(modifier: Modifier, background: Color) {
    val reduce = LocalReduceMotion.current
    val phase = if (reduce) {
        null
    } else {
        rememberInfiniteTransition(label = "badge").animateFloat(
            0f,
            1f,
            infiniteRepeatable(tween(Motion.BREATHE_MS / 2, easing = Motion.EaseInOutSine), RepeatMode.Reverse),
            label = "badge",
        )
    }
    Canvas(modifier.size(14.dp)) {
        val r = size.minDimension / 2f
        drawCircle(background, r)
        drawCircle(RmngColors.Attn.copy(alpha = 0.55f + 0.45f * (phase?.value ?: 1f)), r * 0.68f)
    }
}

@Composable
private fun EmptyFeed(modifier: Modifier) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 24.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Bell, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(24.dp))
        }
        Spacer(Modifier.height(12.dp))
        Text("Nothing needs you", style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(4.dp))
        Text(
            "When a clone stops working, it shows up here and on your watch.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}
