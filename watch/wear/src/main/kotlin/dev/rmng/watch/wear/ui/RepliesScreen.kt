package dev.rmng.watch.wear.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.SwitchButtonDefaults
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.border
import dev.rmng.watch.wear.ui.motion.colors
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.PressHaptic
import dev.rmng.watch.wear.ui.motion.SwipeAway
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngType
import kotlinx.coroutines.launch

/**
 * The quick reply list of a session, over its transcript: it rises in on the settle spring,
 * each reply staggered 28 ms. A tap sends the reply: its button becomes the green bubble that
 * flies into the thread ([onSend] gets the button's bounds) while the list sinks away.
 * Interrupt sends with priority now. The last button opens the keyboard and dictation.
 */
@Composable
fun ReplySheet(
    replies: List<String>,
    enabled: Boolean,
    onSend: (text: String, now: Boolean, from: Rect) -> Unit,
    onType: (now: Boolean) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val motion = LocalMotion.current
    val ambient = LocalAmbient.current
    var now by rememberSaveable { mutableStateOf(false) }
    val open = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val close by rememberUpdatedState(onClose)
    var leaving by remember { mutableStateOf(false) }
    var sentReply by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { open.animateTo(1f, motion.settle(visibilityThreshold = 0.001f)) }
    fun leave(then: () -> Unit = {}) {
        if (leaving) return
        leaving = true
        then()
        scope.launch {
            open.animateTo(0f, motion.exit(Motion.SHORT_MS))
            close()
        }
    }
    val state = rememberTransformingLazyColumnState()
    val spec = rememberTransformationSpec()

    SwipeAway(enabled = !leaving, onDismiss = { leave() }, modifier = modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val p = open.value
                    alpha = p.coerceIn(0f, 1f)
                    translationY = (1f - p) * 24.dp.toPx()
                }
                .background(RmngColors.Bg)
                .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } },
        ) {
            ScreenScaffold(scrollState = state, scrollIndicator = { ListScrollIndicator(state) }) { padding ->
                val side = rowSide()
                val crown = rememberCardCrown(state)
                TransformingLazyColumn(
                    state = state,
                    modifier = crown.modifier,
                    contentPadding = PaddingValues(start = side, end = side, top = padding.calculateTopPadding() + 4.dp, bottom = padding.calculateBottomPadding() + 12.dp),
                    rotaryScrollableBehavior = crown.behavior,
                ) {
                    item(key = "title") {
                        Text(
                            "Quick reply",
                            style = RmngType.LabelS,
                            color = RmngColors.OnSurfaceVar,
                            modifier = Modifier.transformedHeight(this, spec).fillMaxWidth(),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        )
                    }
                    item(key = "now") {
                        SwitchButton(
                            checked = now,
                            onCheckedChange = { now = it },
                            modifier = Modifier.transformedHeight(this, spec).fillMaxWidth(),
                            transformation = SurfaceTransformation(spec),
                            colors = SwitchButtonDefaults.switchButtonColors(
                                checkedContainerColor = if (ambient.active) Color.Transparent else RmngColors.AttnDeep,
                                checkedContentColor = RmngColors.OnAttnDeep,
                                checkedSecondaryContentColor = RmngColors.AttnTx,
                                checkedThumbColor = RmngColors.OnAttnDeep,
                                checkedTrackColor = RmngColors.Attn,
                                checkedThumbIconColor = RmngColors.Attn,
                                uncheckedContainerColor = if (ambient.active) Color.Transparent else RmngColors.SurfaceLow,
                            ),
                            label = { Text("Interrupt") },
                            secondaryLabel = { Text(if (now) "stops the turn first" else "after the turn") },
                        )
                    }
                    itemsIndexed(replies, key = { _, r -> "r:$r" }) { i, reply ->
                        var bounds by remember { mutableStateOf(Rect.Zero) }
                        val flying = leaving && sentReply == reply
                        val press = remember { MutableInteractionSource() }
                        PressHaptic(press, Haptic.CLICK, enabled)
                        Button(
                            onClick = {
                                if (!leaving) {
                                    sentReply = reply
                                    leave { onSend(reply, now, bounds) }
                                }
                            },
                            enabled = enabled,
                            interactionSource = press,
                            modifier = Modifier
                                .transformedHeight(this, spec)
                                .fillMaxWidth()
                                .onGloballyPositioned { bounds = it.boundsInRoot() }
                                .graphicsLayer {
                                    val local = ((open.value - 0.12f - 0.05f * i.coerceAtMost(Motion.STAGGER_CAP)) / 0.6f).coerceIn(0f, 1f)
                                    translationY = (1f - local) * 16.dp.toPx()
                                    // The tapped reply has become the bubble in the air: it leaves at once.
                                    alpha = if (flying) 0f else local
                                },
                            transformation = SurfaceTransformation(spec),
                            colors = ambient.colors(ButtonDefaults.filledTonalButtonColors(containerColor = RmngColors.Surface, contentColor = RmngColors.OnSurface)),
                            border = ambient.border(RmngColors.Surface),
                            label = { Text(reply, maxLines = 3, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                    item(key = "type") {
                        Button(
                            onClick = { if (!leaving) leave { onType(now) } },
                            enabled = enabled,
                            modifier = Modifier.transformedHeight(this, spec).fillMaxWidth(),
                            transformation = SurfaceTransformation(spec),
                            colors = ButtonDefaults.outlinedButtonColors(),
                            border = ButtonDefaults.outlinedButtonBorder(enabled = enabled),
                            icon = { ButtonIcon(Icons.Keyboard, null) },
                            label = { Text("Type or dictate") },
                        )
                    }
                }
            }
        }
    }
}
