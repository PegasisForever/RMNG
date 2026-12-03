package dev.rmng.watch.wear.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.wear.R
import dev.rmng.watch.wear.core.Ask
import dev.rmng.watch.wear.core.Format
import dev.rmng.watch.wear.core.Line
import dev.rmng.watch.wear.core.ToolState
import dev.rmng.watch.wear.ui.motion.GlyphState
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.ambientFill
import dev.rmng.watch.wear.ui.motion.hiddenInAmbient
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.PressHaptic
import dev.rmng.watch.wear.ui.motion.RevealText
import dev.rmng.watch.wear.ui.motion.StatusGlyph
import dev.rmng.watch.wear.ui.theme.AmbientInk
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngType
import dev.rmng.watch.wear.ui.theme.lineBox
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.foundation.layout.wrapContentWidth

/** The agent's mark (DESIGN.md: claude.svg, chatgpt.svg, a cursor glyph), as vector drawables. */
@Composable
fun AgentMark(agent: Agent, modifier: Modifier = Modifier, size: Dp = 12.dp) {
    val res = when (agent) {
        Agent.CLAUDE -> R.drawable.ic_agent_claude
        Agent.CODEX -> R.drawable.ic_agent_codex
        Agent.CURSOR -> R.drawable.ic_agent_cursor
        Agent.UNKNOWN -> R.drawable.ic_agent_cursor
    }
    Image(painterResource(res), contentDescription = Format.agentLabel(agent), modifier = modifier.size(size))
}

/** The short tool line of a chip: a command as is, a file tool with the file's name (Session.dc.html "Edit web.rs"). */
fun chipText(name: String, text: String): String {
    val t = text.trim().lineSequence().firstOrNull()?.trim().orEmpty()
    return when (name) {
        "Bash", "shell", "exec_command", "local_shell" -> t.ifEmpty { name }
        "Read", "Edit", "Write", "MultiEdit", "NotebookEdit" -> "$name " + t.substringAfterLast('/').ifEmpty { t }
        else -> if (t.isEmpty()) name else "$name $t"
    }
}

/**
 * A tool call as one line (Session.dc.html): its 14 dp glyph (a spinning arc while it runs, a
 * check or cross once the result arrives) and, 8 dp on, its command in Google Sans Code: blue
 * while it runs, grey once done. A tap shows the result, its first [RESULT_SHOWN] characters.
 * A longer one ends with Open on phone when [onOpenOnPhone] is set.
 */
@Composable
fun ToolChip(line: Line.Tool, expanded: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier, onOpenOnPhone: (() -> Unit)? = null) {
    val motion = LocalMotion.current
    val state = when (line.state) {
        ToolState.RUNNING -> GlyphState.RUNNING
        ToolState.DONE -> GlyphState.DONE
        ToolState.FAILED -> GlyphState.FAILED
        ToolState.STOPPED -> GlyphState.STILL
    }
    val ink by animateColorAsState(
        when (line.state) {
            ToolState.RUNNING -> RmngColors.WorkTx
            ToolState.FAILED -> RmngColors.AttnTx
            else -> RmngColors.OnSurfaceVar
        },
        motion.timed(Motion.SHORT_MS),
        label = "chip ink",
    )
    Column(
        modifier
            .fillMaxWidth()
            .clickable(enabled = line.result != null, interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onToggle),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            StatusGlyph(state, size = 14.dp, modifier = Modifier.padding(top = 1.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                chipText(line.name, line.text),
                style = RmngType.Code,
                color = ink,
                maxLines = if (expanded) 3 else 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (expanded && line.result != null) {
            Text(
                Format.clip(line.result, RESULT_SHOWN),
                style = RmngType.Code,
                color = if (line.state == ToolState.FAILED) RmngColors.AttnTx else RmngColors.OnSurfaceVar,
                modifier = Modifier.padding(start = 22.dp, top = 2.dp),
            )
            if (onOpenOnPhone != null && line.result.length > RESULT_SHOWN) {
                OpenOnPhonePill(onOpenOnPhone)
            }
        }
    }
}

/** The most of a tool result the watch shows. */
const val RESULT_SHOWN = 900

/**
 * Assistant text: typed out when new ([reveal]), lit word by word when read aloud
 * ([spokenWord]). A subagent's text is smaller and softer.
 */
@Composable
fun SaidText(
    line: Line.Said,
    reveal: Boolean,
    onRevealed: () -> Unit,
    spokenWord: Int,
    modifier: Modifier = Modifier,
) {
    RevealText(
        text = line.text,
        // A subagent's text: `t-body-m` at the reading line height of 1.33, in the secondary grey.
        style = if (line.sidechain) RmngType.BodyM.copy(lineHeight = 19.sp) else RmngType.Read,
        color = if (line.sidechain) RmngColors.OnSurfaceVar else RmngColors.OnSurface,
        reveal = reveal,
        onRevealed = onRevealed,
        spokenWord = spokenWord,
        // The row slides up into view first: the words start once it is there.
        startDelayMs = 140,
        modifier = modifier.fillMaxWidth(),
    )
}

/** A prompt that is not the operator's: a peer session's message, or a subagent's task. */
@Composable
fun OtherPrompt(line: Line.Prompt, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        Text(
            line.text,
            style = RmngType.Bubble,
            color = RmngColors.OnSurfaceVar,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Start,
            modifier = Modifier
                .fillMaxWidth(BUBBLE_SHARE)
                .wrapContentWidth(Alignment.End)
                .ambientFill(RmngColors.SurfaceLow, BubbleCorners)
                .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

/** A title change or a compaction, as a quiet centered line between hairlines. */
@Composable
fun NoteLine(text: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).height(1.dp).background(RmngColors.Surface))
        Text(
            text,
            style = RmngType.BodyS,
            color = RmngColors.OnSurfaceVar,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp),
        )
        Box(Modifier.weight(1f).height(1.dp).background(RmngColors.Surface))
    }
}

/**
 * A subagent's rows sit indented behind a hairline, and the first row of each run carries the
 * agent's label ("read:api").
 */
@Composable
fun Sidechain(label: String?, first: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Row(modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
        Box(
            Modifier
                .padding(start = 2.dp, end = 8.dp, top = if (first) 3.dp else 0.dp)
                .width(1.dp)
                .fillMaxHeight()
                .background(RmngColors.Surface),
        )
        Column(Modifier.weight(1f)) {
            if (first && !label.isNullOrBlank()) {
                Text(label, style = RmngType.BodyS, color = RmngColors.WorkTx, maxLines = 1)
                Spacer(Modifier.height(2.dp))
            }
            content()
        }
    }
}

/**
 * The question of a waiting session (Waiting.dc.html): the question centered in `t-read` at
 * 500, balanced over its lines, or the tool a permission prompt asks about. Its options are
 * list items of their own ([AskOption]).
 */
@Composable
fun AskCard(ask: Ask, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 3.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ask.question?.let {
            Text(
                it,
                style = RmngType.Read.copy(fontWeight = FontWeight(500), lineBreak = LineBreak.Heading),
                color = RmngColors.OnSurface,
                textAlign = TextAlign.Center,
                maxLines = 6,
                overflow = TextOverflow.Ellipsis,
            )
        }
        ask.detail?.let {
            Text(
                it,
                style = RmngType.Code,
                color = RmngColors.WaitTx,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .ambientFill(RmngColors.WaitDeep, RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }
}

/**
 * One option of a question (Waiting.dc.html): its number on a 26 dp `--wait-deep` badge, then
 * the option in `t-body-l`, 12 dp on, wrapping. The number key under the options picks it.
 */
@Composable
fun AskOption(number: Int, text: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(horizontal = 9.dp), verticalAlignment = Alignment.Top) {
        Box(Modifier.size(26.dp).ambientFill(RmngColors.WaitDeep, CircleShape), contentAlignment = Alignment.Center) {
            Text("$number", style = RmngType.TitleS, color = RmngColors.WaitTx, modifier = Modifier.lineBox(RmngType.TitleS))
        }
        Spacer(Modifier.width(12.dp))
        Text(
            text,
            style = RmngType.BodyL,
            color = RmngColors.OnSurface,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/**
 * The quick replies under the newest row: one tap sends one, and the chip becomes the bubble
 * that flies up into the thread. The last chip opens the full list.
 */
@Composable
fun ReplyChips(replies: List<String>, enabled: Boolean, onSend: (String, Rect) -> Unit, onMore: () -> Unit, modifier: Modifier = Modifier) {
    // The chips' touch areas meet: 5 dp apart as drawn, they need no gap of their own.
    FlowRow(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(0.dp, Alignment.CenterHorizontally),
    ) {
        // Two short replies fit one line on the round screen's lower half, a long one goes alone.
        val n = if (replies.size >= 2 && replies[0].length + replies[1].length <= 18) 2 else 1
        replies.take(n).forEach { r -> Chip(r, enabled, onClick = { b -> onSend(r, b) }) }
        Chip(null, enabled, icon = Icons.More, description = "More replies", onClick = { onMore() })
    }
}

/**
 * A quick reply chip: 30 dp drawn, in a [MIN_TOUCH] touch area. The touch area takes the room
 * around the chip, so the row of chips stands 48 dp tall.
 */
@Composable
private fun Chip(text: String?, enabled: Boolean, icon: ImageVector? = null, description: String? = null, onClick: (Rect) -> Unit) {
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK, enabled)
    val pressed by press.collectIsPressedAsState()
    val motion = LocalMotion.current
    val sink by animateFloatAsState(if (pressed) 0.94f else 1f, motion.snappy(), label = "chip press")
    var bounds by remember { mutableStateOf(Rect.Zero) }
    Box(
        Modifier
            .sizeIn(minWidth = MIN_TOUCH, minHeight = MIN_TOUCH)
            .clickable(interactionSource = press, indication = null, enabled = enabled) { onClick(bounds) }
            .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier)
            // Half the 5 dp gap between two drawn chips, inside each touch area.
            .padding(horizontal = 2.5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .heightIn(min = 30.dp)
                .onGloballyPositioned { bounds = it.boundsInRoot() }
                .graphicsLayer {
                    scaleX = sink
                    scaleY = sink
                    alpha = if (enabled) 1f else 0.4f
                }
                .ambientFill(RmngColors.Surface, RoundedCornerShape(50))
                .padding(horizontal = if (text != null) 12.dp else 9.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (text != null) {
                Text(text, style = RmngType.LabelM, color = RmngColors.OnSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else if (icon != null) {
                Icon(icon, contentDescription = null, tint = RmngColors.OnSurface, modifier = Modifier.size(18.dp))
            }
        }
    }
}

/**
 * A round side button of the session screen (Session.dc.html: Interrupt in rose, Read aloud
 * in grey). It sinks while pressed and clicks on the press.
 */
@Composable
fun SideButton(
    description: String,
    container: Color,
    onClick: (Rect) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    size: Dp = 32.dp,
    touch: Dp = SIDE_TOUCH,
    content: @Composable () -> Unit,
) {
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK, enabled)
    val pressed by press.collectIsPressedAsState()
    val motion = LocalMotion.current
    val sink by animateFloatAsState(if (pressed) 0.88f else 1f, motion.snappy(), label = "side press")
    val color by animateColorAsState(container, motion.timed(Motion.SHORT_MS), label = "side color")
    var bounds by remember { mutableStateOf(Rect.Zero) }
    // A touch area bigger than the drawn circle, so the small button is easy to hit.
    Box(
        modifier
            .size(touch)
            .clickable(interactionSource = press, indication = null, enabled = enabled) { onClick(bounds) }
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(size)
                .onGloballyPositioned { bounds = it.boundsInRoot() }
                .graphicsLayer {
                    scaleX = sink
                    scaleY = sink
                    alpha = if (enabled) 1f else 0.4f
                }
                .ambientFill(color, CircleShape),
            contentAlignment = Alignment.Center,
        ) { content() }
    }
}

/**
 * The number keys of a waiting session (Waiting.dc.html), the list's last item: the keys rise
 * from below on the settle spring and each key pops in 28 ms after the one before. Keys are
 * 60 dp circles 4 dp apart, smaller when the row would be wider than [width], but never under
 * 48 dp: keys that would be smaller wrap to a second row at 48 dp, Wear's smallest icon button
 * (four keys stand two by two, and both rows fit over Esc on the 45 mm screen). Key 1 is filled
 * `--wait-fill`, the others `--wait-deep`, so key 1 is the only bright one. Each key's touch
 * area is its circle and half the gap on each side.
 */
@Composable
fun KeyRow(
    keys: List<String>,
    enabled: Boolean,
    onKey: (String) -> Unit,
    width: Dp,
    modifier: Modifier = Modifier,
) {
    val motion = LocalMotion.current
    val gap = KEY_GAP
    val (perRow, keySize) = keyGrid(keys.size, width)
    val rise = remember { Animatable(if (motion.reduced) 1f else 0f) }
    LaunchedEffect(Unit) { rise.animateTo(1f, motion.settle(visibilityThreshold = 0.001f)) }
    Column(
        modifier.graphicsLayer {
            val r = rise.value
            translationY = (1f - r) * KEY_RISE.toPx()
            alpha = r.coerceIn(0f, 1f)
        },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        keys.chunked(perRow).forEachIndexed { row, line ->
            if (row > 0) Spacer(Modifier.height(gap))
            Row(horizontalArrangement = Arrangement.Center) {
                line.forEachIndexed { j, key ->
                    NumberKey(key, row * perRow + j, keySize, gap, enabled, onKey)
                }
            }
        }
    }
}

/**
 * How [n] keys fit in [width]: keys per row and the key size. One row when each key gets
 * [MIN_KEY] or more, up to [KEY_SIZE]. Else the fewest rows that give them [MIN_KEY], the keys
 * spread evenly over them.
 */
fun keyGrid(n: Int, width: Dp): Pair<Int, Dp> {
    val count = n.coerceAtLeast(1)
    val fit = ((width / (MIN_KEY + KEY_GAP)).toInt()).coerceAtLeast(1)
    if (count <= fit) return count to minOf(KEY_SIZE, width / count - KEY_GAP)
    val rows = (count + fit - 1) / fit
    return (count + rows - 1) / rows to MIN_KEY
}

@Composable
private fun NumberKey(key: String, i: Int, keySize: Dp, gap: Dp, enabled: Boolean, onKey: (String) -> Unit) {
    val motion = LocalMotion.current
    val pop = remember { Animatable(if (motion.reduced) 1f else 0f) }
    LaunchedEffect(Unit) { pop.animateTo(1f, motion.pop(delayMs = 120 + Motion.STAGGER_MS * i)) }
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK, enabled)
    val pressed by press.collectIsPressedAsState()
    val container = if (i == 0) RmngColors.WaitFill else RmngColors.WaitDeep
    val ink = (if (i == 0) RmngColors.WaitDeep else RmngColors.WaitTx).let { if (LocalAmbient.current.active) AmbientInk.on(container, it) else it }
    Box(
        Modifier
            .size(width = keySize + gap, height = keySize.coerceAtLeast(MIN_TOUCH))
            .clickable(interactionSource = press, indication = null, enabled = enabled) { onKey(key) }
            .semantics { contentDescription = "Press $key" },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(keySize)
                .graphicsLayer {
                    val p = pop.value
                    val s = lerp(0.6f, 1f, p) * if (pressed) 0.9f else 1f
                    scaleX = s
                    scaleY = s
                    alpha = p.coerceIn(0f, 1f)
                }
                .ambientFill(container, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(key, style = RmngType.NumXs, color = ink, modifier = Modifier.lineBox(RmngType.NumXs))
        }
    }
}

private val KEY_SIZE = 60.dp
private val KEY_GAP = 4.dp

/** The smallest key: Material's 48 dp touch target. */
private val MIN_KEY = 48.dp

/** Waiting.dc.html's key row rises 60 dp into place. */
private val KEY_RISE = 60.dp

/**
 * Esc, the edge button of a waiting session (ExtraSmall, `--surface`): it leaves the dialog (a
 * refusal on a permission prompt). The screen's scaffold grows it from the bottom edge as the
 * list reaches its end, under the number keys. It hides in ambient, at the bezel.
 */
@Composable
fun BoxScope.EscEdgeButton(enabled: Boolean, onEsc: () -> Unit) {
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK, enabled)
    EdgeButton(
        onClick = onEsc,
        modifier = Modifier.semantics { contentDescription = "Press Esc" }.hiddenInAmbient(LocalAmbient.current),
        buttonSize = EdgeButtonSize.ExtraSmall,
        enabled = enabled,
        interactionSource = press,
        colors = ButtonDefaults.buttonColors(containerColor = RmngColors.Surface, contentColor = RmngColors.OnSurface),
    ) {
        Text("Esc", style = RmngType.LabelM)
    }
}

/**
 * "N new" over the bottom controls, while the operator reads further up and records keep
 * arriving. It rises in and pulses once (a ring leaves it). A tap goes to the newest row. In
 * ambient it is an outline with a black inside, so the rows under it do not show through.
 */
@Composable
fun NewPill(count: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val motion = LocalMotion.current
    val pulse = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        if (!motion.reduced) pulse.animateTo(1f, motion.timed(Motion.LONG_MS + 200, easing = Motion.Ripple))
    }
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK)
    val ink = if (LocalAmbient.current.active) AmbientInk.on(RmngColors.WorkTx, RmngColors.Bg) else RmngColors.Bg
    // The drawn pill is about 22 dp tall: the touch area around it is [MIN_TOUCH].
    Box(
        modifier
            .sizeIn(minWidth = MIN_TOUCH, minHeight = MIN_TOUCH)
            .clickable(interactionSource = press, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .drawBehind {
                    val p = pulse.value
                    if (p <= 0f || p >= 1f) return@drawBehind
                    val grow = 8.dp.toPx() * p
                    drawRoundRect(
                        RmngColors.Work.copy(alpha = 0.5f * (1f - p)),
                        topLeft = Offset(-grow, -grow),
                        size = androidx.compose.ui.geometry.Size(size.width + grow * 2, size.height + grow * 2),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2f + grow),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.5.dp.toPx()),
                    )
                }
                .graphicsLayer {
                    val p = pulse.value
                    val s = 1f + 0.08f * kotlin.math.sin(p * Math.PI.toFloat())
                    scaleX = s
                    scaleY = s
                }
                .ambientFill(RmngColors.WorkTx, RoundedCornerShape(50), opaque = true)
                .padding(horizontal = 12.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Down, contentDescription = null, tint = ink, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(4.dp))
            Text("$count new", style = RmngType.LabelS.copy(fontWeight = FontWeight(650)), color = ink)
        }
    }
}

/**
 * Talk on Speak's right shoulder, in Read aloud's old place (`--surface`, the voice wave in
 * `--on-surface`): it starts a call with Gemini about the session. While auto read aloud speaks,
 * it shows the moving equalizer and a tap stops the reading.
 */
@Composable
fun TalkButton(speaking: Boolean, enabled: Boolean, onTalk: () -> Unit, onStopReading: () -> Unit, modifier: Modifier) {
    SideButton(
        if (speaking) "Stop reading" else "Talk",
        RmngColors.Surface,
        onClick = { if (speaking) onStopReading() else onTalk() },
        enabled = speaking || enabled,
        size = SIDE_BUTTON,
        touch = SIDE_BUTTON,
        modifier = modifier,
    ) {
        if (speaking) {
            dev.rmng.watch.wear.ui.motion.Equalizer(true, color = RmngColors.WorkTx, size = 22.dp)
        } else {
            Icon(Icons.TalkLine, contentDescription = null, tint = RmngColors.OnSurface, modifier = Modifier.size(22.dp))
        }
    }
}

/**
 * "Talk it through" under a waiting session's keys: a `--surface` pill with the voice wave
 * that starts a call with Gemini about the question. While [pinch] is set the double pinch
 * starts it too, and its hint stands in for the wave.
 */
@Composable
fun TalkChip(onTalk: () -> Unit, pinch: PinchSpot?, modifier: Modifier = Modifier) {
    val press = remember { MutableInteractionSource() }
    PressHaptic(press, Haptic.CLICK)
    val pressed by press.collectIsPressedAsState()
    val motion = LocalMotion.current
    val sink by animateFloatAsState(if (pressed) 0.94f else 1f, motion.snappy(), label = "talk chip press")
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val density = androidx.compose.ui.platform.LocalDensity.current
    androidx.compose.foundation.layout.BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        // The 41 mm screen has no room for the wave beside the words: the words stay whole.
        val withWave = remember(maxWidth, measurer, density) {
            with(density) { measurer.measure(TALK_CHIP_LABEL, RmngType.LabelM, maxLines = 1).size.width.toDp() } + 18.dp + 6.dp + 28.dp <= maxWidth
        }
        Box(
            Modifier
                .sizeIn(minWidth = MIN_TOUCH, minHeight = MIN_TOUCH)
                .clickable(interactionSource = press, indication = null, onClick = onTalk)
                .semantics { contentDescription = "Talk it through" },
            contentAlignment = Alignment.Center,
        ) {
            Row(
                Modifier
                    .heightIn(min = 34.dp)
                    .graphicsLayer {
                        scaleX = sink
                        scaleY = sink
                    }
                    .ambientFill(RmngColors.Surface, RoundedCornerShape(50))
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val label: @Composable () -> Unit = { Text(TALK_CHIP_LABEL, style = RmngType.LabelM, color = RmngColors.OnSurface, maxLines = 1) }
                if (withWave) {
                    val wave: @Composable () -> Unit = { Icon(Icons.TalkLine, contentDescription = null, tint = RmngColors.OnSurface, modifier = Modifier.size(18.dp)) }
                    if (pinch != null) PinchHint(pinch, size = androidx.wear.compose.material3.onehandedgesture.OneHandedGestureIndicatorSize.Small, tint = RmngColors.OnSurface) { wave() } else wave()
                    Spacer(Modifier.width(6.dp))
                    label()
                } else {
                    if (pinch != null) PinchHint(pinch, tint = RmngColors.OnSurface) { label() } else label()
                }
            }
        }
    }
}

private const val TALK_CHIP_LABEL = "Talk it through"
