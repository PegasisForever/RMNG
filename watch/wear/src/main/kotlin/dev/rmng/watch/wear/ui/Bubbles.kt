package dev.rmng.watch.wear.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Text
import dev.rmng.watch.wear.core.PendingSend
import dev.rmng.watch.wear.core.SendStage
import dev.rmng.watch.wear.ui.motion.AMBIENT_LINE
import dev.rmng.watch.wear.ui.motion.GlyphState
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.ambientFill
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.StatusGlyph
import dev.rmng.watch.wear.ui.motion.shake
import dev.rmng.watch.wear.ui.motion.FAINTEST
import dev.rmng.watch.wear.ui.theme.AmbientInk
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngType

/** Session.dc.html's bubble corners: 20 20 4 20 dp, the small one at the bottom right. */
internal val BubbleCorners = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 4.dp, bottomStart = 20.dp)

/** A bubble is at most 84% of the thread's width. */
internal const val BUBBLE_SHARE = 0.84f

/**
 * What the operator said (Session.dc.html): `--mine-deep`, its text in `--on-mine-deep`
 * (`t-bubble`). [surface] (0 to 1, read at draw time) fades the fill in, for a bubble still
 * landing. A [failed] bubble turns `--attn-deep`. In ambient the fill is an outline.
 */
@Composable
fun OperatorBubble(
    text: String,
    modifier: Modifier = Modifier,
    surface: () -> Float = { 1f },
    failed: Boolean = false,
    maxLines: Int = 6,
) {
    val ambient = LocalAmbient.current
    Box(
        modifier
            .drawBehind {
                val a = surface().coerceIn(0f, 1f)
                if (a <= 0f) return@drawBehind
                val fill = if (failed) RmngColors.AttnDeep else RmngColors.MineDeep
                val dim = ambient.dim
                if (dim < 1f) {
                    val outline = BubbleCorners.createOutline(size, layoutDirection, this)
                    drawOutline(outline, fill, alpha = a * (1f - dim))
                }
                if (dim > 0f) {
                    val w = AMBIENT_LINE.toPx()
                    val rim = BubbleCorners.createOutline(Size(size.width - w, size.height - w), layoutDirection, this)
                    translate(w / 2f, w / 2f) { drawOutline(rim, AmbientInk.line(fill), alpha = a * dim, style = Stroke(w)) }
                }
            }
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        BasicText(
            text,
            style = RmngType.Bubble.copy(color = if (failed) RmngColors.OnAttnDeep else RmngColors.OnMineDeep),
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * A message the operator sent, at the end of its row: the bubble, right aligned, and under it
 * how the send went. Sending shows a small arc, delivered draws a check (with the confirm
 * haptic on its first frame) and the path it took, failure shakes the bubble with a heavy
 * click and offers Retry with the reason under it. A send that timed out after it went out
 * says "Maybe sent" and offers Send again, without the shake: the text may already be typed.
 *
 * [landing] marks the bubble's bounds for its flight, and [hidden] keeps it empty while the
 * flight is still in the air.
 */
@Composable
fun SentMessage(
    text: String,
    send: PendingSend?,
    modifier: Modifier = Modifier,
    landing: Modifier = Modifier,
    hidden: Boolean = false,
    onRetry: () -> Unit = {},
) {
    val motion = LocalMotion.current
    val haptics = LocalHaptics.current
    val stage = send?.stage
    val failed = stage == SendStage.FAILED
    // The shake plays for a failure seen on screen, not for one already there.
    var lastStage by remember { mutableStateOf(stage) }
    val shake = remember { Animatable(1f) }
    LaunchedEffect(stage) {
        val before = lastStage
        lastStage = stage
        if (stage == SendStage.FAILED && before != SendStage.FAILED && !motion.reduced) {
            haptics.onFrame(Haptic.HEAVY)
            shake.snapTo(0f)
            shake.animateTo(1f, tween(Motion.SHAKE_MS, easing = LinearEasing))
        } else if (stage == SendStage.FAILED && before != SendStage.FAILED) {
            haptics.play(Haptic.HEAVY)
        } else if (stage == SendStage.UNSURE && before != SendStage.UNSURE) {
            haptics.play(Haptic.HEAVY)
        }
    }
    // Room on both sides for the failure shake: the list clips its rows.
    // A bubble that lands from its flight gives a little: down to 96% and back on the bouncy spring.
    val land = remember { Animatable(1f) }
    var wasHidden by remember { mutableStateOf(hidden) }
    LaunchedEffect(hidden) {
        if (wasHidden && !hidden && !motion.reduced) {
            land.snapTo(0.96f)
            land.animateTo(1f, motion.bouncy())
        }
        wasHidden = hidden
    }
    // The failure shake moves the bubble 6 dp to each side: the list does not clip its rows.
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        OperatorBubble(
            text,
            modifier = Modifier
                .fillMaxWidth(BUBBLE_SHARE)
                .wrapContentWidth(Alignment.End)
                .then(landing)
                .graphicsLayer {
                    val s = land.value
                    scaleX = s
                    scaleY = s
                    transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 1f)
                }
                .shake { shake.value }
                .alpha(if (hidden) FAINTEST else 1f),
            failed = failed,
        )
        if (send != null) {
            // The row keeps its room while the bubble flies, so nothing moves when it lands.
            val shown by animateFloatAsState(if (hidden) 0f else 1f, if (hidden) snap() else motion.enter(Motion.MEDIUM_MS), label = "delivery")
            // Never exactly 0: a layer first drawn fully transparent may keep no content to show.
            Box(Modifier.graphicsLayer { alpha = shown.coerceAtLeast(FAINTEST) }) { DeliveryRow(send, onRetry) }
        }
    }
}

/** "· typed into tmux" with its glyph, or the failure and Retry, with the reason under them. */
@Composable
private fun DeliveryRow(send: PendingSend, onRetry: () -> Unit) {
    val haptics = LocalHaptics.current
    val state = when (send.stage) {
        SendStage.SENDING -> GlyphState.RUNNING
        SendStage.SENT -> GlyphState.DONE
        SendStage.FAILED -> GlyphState.FAILED
        // A still amber dot: the echo may still arrive and draw the check.
        SendStage.UNSURE -> GlyphState.STILL
    }
    Column(horizontalAlignment = Alignment.End) {
        Row(
            Modifier.padding(top = 3.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End,
        ) {
            when (send.stage) {
                SendStage.FAILED -> {
                    Text(
                        "Failed",
                        style = RmngType.BodyS,
                        color = RmngColors.AttnTx,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).padding(end = 6.dp),
                    )
                    RetryPill("Retry", onRetry)
                    Spacer(Modifier.width(5.dp))
                }
                SendStage.UNSURE -> {
                    Text(
                        "Maybe sent",
                        style = RmngType.BodyS,
                        color = RmngColors.WaitTx,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).padding(end = 6.dp).semantics { contentDescription = "May have been sent" },
                    )
                    // Not "Retry": the first try may have typed the text already.
                    RetryPill("Send again", onRetry, container = RmngColors.WaitDeep, ink = RmngColors.WaitTx)
                    Spacer(Modifier.width(5.dp))
                }
                else -> Text(
                    when (send.stage) {
                        SendStage.SENDING -> if (send.now) "interrupting" else "sending"
                        else -> send.label ?: "sent"
                    },
                    style = RmngType.BodyS,
                    color = if (send.stage == SendStage.SENT) RmngColors.MineTx else RmngColors.OnSurfaceVar,
                    maxLines = 1,
                    textAlign = TextAlign.End,
                    modifier = Modifier.padding(end = 4.dp),
                )
            }
            StatusGlyph(
                state,
                size = 12.dp,
                runningColor = RmngColors.MineTx,
                // Delivered: the operator's own, so green.
                doneColor = RmngColors.MineTx,
                stillColor = RmngColors.WaitTx,
                onMark = { if (send.stage == SendStage.SENT) haptics.play(Haptic.CONFIRM) },
            )
        }
        val reason = send.error
        if ((send.stage == SendStage.FAILED || send.stage == SendStage.UNSURE) && reason != null) {
            Text(
                reason,
                style = RmngType.BodyS,
                color = RmngColors.OnSurfaceVar,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.End,
                modifier = Modifier.padding(top = 2.dp, end = 2.dp),
            )
        }
    }
}

@Composable
private fun RetryPill(
    label: String,
    onRetry: () -> Unit,
    container: Color = RmngColors.AttnDeep,
    ink: Color = RmngColors.OnAttnDeep,
) {
    val press = remember { MutableInteractionSource() }
    dev.rmng.watch.wear.ui.motion.PressHaptic(press, Haptic.CLICK)
    Text(
        label,
        style = RmngType.LabelS.copy(fontWeight = FontWeight(650)),
        color = ink,
        maxLines = 1,
        modifier = Modifier
            .ambientFill(container, RoundedCornerShape(50))
            .clickable(interactionSource = press, indication = null, onClick = onRetry)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}
