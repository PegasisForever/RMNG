package dev.rmng.watch.wear.tile

import android.content.ComponentName
import android.content.Context
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders
import androidx.wear.protolayout.DimensionBuilders
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.LayoutElementBuilders.LayoutElement
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.TypeBuilders
import androidx.wear.protolayout.expression.AnimationParameterBuilders
import androidx.wear.protolayout.expression.DynamicBuilders.DynamicColor
import androidx.wear.protolayout.expression.DynamicBuilders.DynamicFloat
import androidx.wear.protolayout.expression.DynamicBuilders.DynamicInstant
import androidx.wear.protolayout.expression.DynamicBuilders.DynamicInt32
import androidx.wear.protolayout.expression.DynamicBuilders.DynamicString
import androidx.wear.protolayout.layout.box
import androidx.wear.protolayout.layout.row
import androidx.wear.protolayout.layout.spacer
import androidx.wear.protolayout.material3.ButtonColors
import androidx.wear.protolayout.material3.MaterialScope
import androidx.wear.protolayout.material3.text
import androidx.wear.protolayout.material3.textEdgeButton
import androidx.wear.protolayout.modifiers.clickable
import androidx.wear.protolayout.types.LayoutColor
import androidx.wear.protolayout.types.layoutString
import androidx.wear.tiles.Material3TileService
import androidx.wear.tiles.RequestBuilders.TileRequest
import androidx.wear.tiles.TileBuilders.Tile
import androidx.wear.tiles.tile
import androidx.wear.tiles.timeline
import androidx.wear.tiles.timelineEntry
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.wear.DeepLink
import dev.rmng.watch.wear.MainActivity
import dev.rmng.watch.wear.core.FleetGroups
import dev.rmng.watch.wear.core.GlanceModel
import dev.rmng.watch.wear.ui.theme.RmngColors
import androidx.compose.ui.graphics.toArgb
import java.time.Instant

/**
 * The fleet tile (Tile.dc.html): the ring as one arc per state group, sweeping in when the
 * tile shows, the attention count large in the middle, the counts line, and the first
 * attention clone's title. The top line counts the age of the data. A tap opens the clone that
 * needs the operator, and Continue answers it ([QuickSendActivity]).
 *
 * It reads only the cached summary, which the phone's `/rmng/summary` push and the app keep
 * current. The app asks for a redraw at once when who needs the operator changes, and for any
 * other new summary at most once a minute ([dev.rmng.watch.wear.data.SurfaceUpdater]). The tile
 * sets no freshness interval.
 */
class FleetTileService : Material3TileService(allowDynamicTheme = false) {
    override suspend fun MaterialScope.tileResponse(requestParams: TileRequest): Tile {
        val (summary, savedAt) = SummaryCache(this@FleetTileService).loadStamped()
        val targets = TileTargets.of(summary)
        val layout = fleetTile(GlanceModel.of(summary), targets, tileActions(this@FleetTileService, targets), savedAt)
        return tile(timeline = timeline(timelineEntry(layout)))
    }
}

/** The tile's two clickables: the whole tile, and its edge button. */
class TileActions(val main: ModifiersBuilders.Clickable, val button: ModifiersBuilders.Clickable)

/**
 * The launch actions of [targets]. The app's taps carry the [DeepLink] extras on a component
 * with no action, which is all a tile LaunchAction can carry. Continue also carries the
 * install's [ContinueKey], so its screen knows the tap came from the tile.
 */
fun tileActions(context: Context, targets: TileTargets): TileActions {
    val app = ComponentName(context, MainActivity::class.java)
    val main = when (val tap = targets.main) {
        TileTap.Fleet -> ActionBuilders.launchAction(app)
        is TileTap.Clone -> ActionBuilders.launchAction(
            app,
            mapOf(
                DeepLink.EXTRA_CLONE_ID to ActionBuilders.stringExtra(tap.id),
                DeepLink.EXTRA_OPEN_WAITING to ActionBuilders.booleanExtra(tap.openWaiting),
            ),
        )
        TileTap.Attention -> ActionBuilders.launchAction(app, mapOf(DeepLink.EXTRA_OPEN_ATTENTION to ActionBuilders.booleanExtra(true)))
    }
    val button = when (val b = targets.button) {
        TileButton.Open -> ActionBuilders.launchAction(app)
        is TileButton.Continue -> ActionBuilders.launchAction(
            ComponentName(context, QuickSendActivity::class.java),
            mapOf(
                DeepLink.EXTRA_CLONE_ID to ActionBuilders.stringExtra(b.cloneId),
                ContinueKey.EXTRA to ActionBuilders.stringExtra(ContinueKey.of(context)),
            ),
        )
    }
    return TileActions(clickable(action = main, id = MAIN_ID), clickable(action = button, id = BUTTON_ID))
}

/** The clickable ids, which the renderer tags each clickable view with. */
internal const val MAIN_ID = "main"
internal const val BUTTON_ID = "button"

/**
 * The tile layout (Tile.dc.html). Separate from the service so screenshot tests render it.
 * The count stands at its artboard height, scaled to the screen, because its glyphs reach
 * above its line box: a column could not set them that close. What goes under it is a column
 * of sp text, laid out by [TilePlan] for the screen's size and font scale.
 *
 * [savedAt] is when the watch stored the summary: the top line counts up from it, read against
 * the system clock by the renderer. [now] gives the text a renderer without dynamic values
 * shows.
 */
fun MaterialScope.fleetTile(
    g: GlanceModel,
    targets: TileTargets,
    actions: TileActions,
    savedAt: Long?,
    now: Long = System.currentTimeMillis(),
    width: TextWidth = PaintWidth(deviceConfiguration.fontScale.takeIf { it > 0f } ?: 1f),
): LayoutElement {
    val device = deviceConfiguration
    val w = device.screenWidthDp.toFloat()
    val h = device.screenHeightDp.toFloat()
    val fontScale = device.fontScale.takeIf { it > 0f } ?: 1f
    val k = h / TilePlan.ARTBOARD_DP
    val layers = buildList {
        add(ring(g.groups, g.hasData))
        if (!g.hasData) {
            add(at(TilePlan.RMNG_TOP * k, flexText("RMNG", TilePlan.RMNG_SP, 550, TileColors.OnSurface)))
            add(at(h * 0.4f, flexText("No data yet. Open the app or the phone.", 14f, 450, TileColors.OnSurfaceVar, maxLines = 3), sides = 30f))
        } else {
            val groups = g.groups
            val need = groups.attention > 0
            val plan = TilePlan.of(w, h, fontScale, groups, g.titles.take(TILE_TITLES), width)
            add(at(plan.ageTop, if (savedAt != null) ageText(savedAt, now, plan.agePattern) else flexText("RMNG", TilePlan.RMNG_SP, 550, TileColors.OnSurface)))
            // Sized in dp, as Wear Material 3 sizes its numerals: the font scale does not grow it.
            add(at(plan.countTop, flexText(groups.attention.toString(), plan.countDp / fontScale, 760, if (need) TileColors.AttnHi else TileColors.OnSurface, tabular = true)))
            val below = LayoutElementBuilders.Column.Builder()
                .setWidth(DimensionBuilders.expand())
                .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                .addContent(flexText("need you", TilePlan.NEED_SP, 550, if (need) TileColors.AttnTx else TileColors.OnSurfaceVar))
                .addContent(spacer(height = DimensionBuilders.dp(plan.needGap)))
                .apply { plan.lines.forEach { addContent(counts(it)) } }
                .apply {
                    val title = plan.title ?: return@apply
                    addContent(spacer(height = DimensionBuilders.dp(plan.titleGap)))
                    addContent(
                        LayoutElementBuilders.Box.Builder()
                            .setWidth(DimensionBuilders.dp(plan.titleWidth))
                            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                            .addContent(titleRow(title))
                            .build(),
                    )
                }
                .build()
            add(at(plan.belowTop, below))
        }
        add(
            box(
                edgeButton(targets.button, actions.button),
                width = DimensionBuilders.expand(),
                height = DimensionBuilders.expand(),
                verticalAlignment = LayoutElementBuilders.VERTICAL_ALIGN_BOTTOM,
            ),
        )
    }
    return LayoutElementBuilders.Box.Builder()
        .setWidth(DimensionBuilders.expand())
        .setHeight(DimensionBuilders.expand())
        .setModifiers(ModifiersBuilders.Modifiers.Builder().setClickable(actions.main).build())
        .apply { layers.forEach { addContent(it) } }
        .build()
}

/**
 * Continue in `--mine`, the operator's own action, as the app's Speak. Open in `--surface`.
 * Continue goes to the first clone that needs the operator. The tile names that clone when its
 * title fits, and the Continue screen always names it.
 */
private fun MaterialScope.edgeButton(button: TileButton, onClick: ModifiersBuilders.Clickable): LayoutElement {
    val reply = button is TileButton.Continue
    val container = if (reply) TileColors.Mine else TileColors.Surface
    val ink = if (reply) TileColors.OnMine else TileColors.OnSurface
    return textEdgeButton(
        onClick = onClick,
        colors = ButtonColors(containerColor = container, iconColor = ink, labelColor = ink, secondaryLabelColor = ink),
    ) { text((if (reply) "Continue" else "Open").layoutString, color = ink) }
}

/**
 * The age of the summary (`t-label-s`): [TileAge]'s reading as a dynamic string the renderer
 * evaluates against the system clock each second, in `--on-surface-var`, and `--wait-tx` once
 * it is stale. [pattern] reserves the width of its widest form.
 */
private fun ageText(savedAt: Long, now: Long, pattern: String): LayoutElement {
    val (text, color) = ageExpressions(savedAt)
    val staticColor = if (TileAge.stale(now - savedAt)) TileColors.WaitTx else TileColors.OnSurfaceVar
    return LayoutElementBuilders.Text.Builder()
        .setText(TypeBuilders.StringProp.Builder(TileAge.text(now - savedAt)).setDynamicValue(text).build())
        .setLayoutConstraintsForDynamicText(
            TypeBuilders.StringLayoutConstraint.Builder(pattern).setAlignment(LayoutElementBuilders.TEXT_ALIGN_CENTER).build(),
        )
        .setFontStyle(flexStyle(TilePlan.AGE_SP, TilePlan.AGE_WEIGHT, staticColor, dynamicColor = color))
        .setMaxLines(1)
        .setMultilineAlignment(LayoutElementBuilders.TEXT_ALIGN_CENTER)
        .build()
}

/**
 * The age line's text and color as dynamic expressions: the time from [savedAt] to the
 * platform clock, read as [TileAge.text] reads it, and amber from [TileAge.STALE_MINUTES] on.
 */
internal fun ageExpressions(savedAt: Long): Pair<DynamicString, DynamicColor> {
    val age = DynamicInstant.withSecondsPrecision(Instant.ofEpochMilli(savedAt))
        .durationUntil(DynamicInstant.platformTimeWithSecondsPrecision())
    val minutes = age.toIntMinutes()
    val hours = age.toIntHours()
    fun ago(n: DynamicInt32, unit: String) =
        n.format().concat(DynamicString.constant("$unit ago"))
    val text = DynamicString.onCondition(minutes.lt(1)).use(TileAge.JUST_NOW).elseUse(
        DynamicString.onCondition(minutes.lt(60)).use(ago(minutes, "m")).elseUse(
            DynamicString.onCondition(hours.lt(24)).use(ago(hours, "h")).elseUse(ago(age.toIntDays(), "d")),
        ),
    )
    val color = DynamicColor.onCondition(minutes.gte(TileAge.STALE_MINUTES))
        .use(TileColors.WaitTx.staticArgb)
        .elseUse(TileColors.OnSurfaceVar.staticArgb)
    return text to color
}

/** [element] centered across the screen with its top [top] dp down, [sides] dp in from each side. */
private fun at(top: Float, element: LayoutElement, sides: Float = 0f): LayoutElement =
    LayoutElementBuilders.Box.Builder()
        .setWidth(DimensionBuilders.expand())
        .setHeight(DimensionBuilders.expand())
        .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_TOP)
        .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
        .setModifiers(
            ModifiersBuilders.Modifiers.Builder()
                .setPadding(
                    ModifiersBuilders.Padding.Builder()
                        .setTop(DimensionBuilders.dp(top))
                        .setStart(DimensionBuilders.dp(sides))
                        .setEnd(DimensionBuilders.dp(sides))
                        .build(),
                )
                .build(),
        )
        .addContent(element)
        .build()

/**
 * The system Roboto Flex at a mockup type token: [size] sp at [weight], width 110, tracking
 * 0.4 sp for text and none for numerals. The renderer has no 84 sp role: the largest Wear
 * numeral token is 60.
 */
private fun flexStyle(
    size: Float,
    weight: Int,
    color: LayoutColor,
    tabular: Boolean = false,
    dynamicColor: DynamicColor? = null,
): LayoutElementBuilders.FontStyle {
    val settings = buildList {
        add(LayoutElementBuilders.FontSetting.weight(weight))
        add(LayoutElementBuilders.FontSetting.width(110f))
        if (tabular) add(LayoutElementBuilders.FontSetting.tabularNum())
    }
    return LayoutElementBuilders.FontStyle.Builder()
        .setPreferredFontFamilies(LayoutElementBuilders.FontStyle.ROBOTO_FLEX_FONT)
        .setSize(DimensionBuilders.sp(size))
        // The weight enum is the fallback for renderers without variable fonts.
        .setWeight(
            if (weight >= 600) LayoutElementBuilders.FONT_WEIGHT_BOLD else LayoutElementBuilders.FONT_WEIGHT_NORMAL,
        )
        .setLetterSpacing(DimensionBuilders.em(if (tabular) 0f else 0.4f / size))
        .setSettings(*settings.toTypedArray())
        .setColor(
            if (dynamicColor == null) color.argbProp() else ColorBuilders.ColorProp.Builder(color.staticArgb).setDynamicValue(dynamicColor).build(),
        )
        .build()
}

private fun flexText(text: String, size: Float, weight: Int, color: LayoutColor, tabular: Boolean = false, maxLines: Int = 1): LayoutElement =
    LayoutElementBuilders.Text.Builder()
        .setText(text)
        .setFontStyle(flexStyle(size, weight, color, tabular))
        .setMaxLines(maxLines)
        .setMultilineAlignment(LayoutElementBuilders.TEXT_ALIGN_CENTER)
        .setOverflow(LayoutElementBuilders.TEXT_OVERFLOW_ELLIPSIZE)
        .build()

/** One line of "4 working · 2 idle · 1 offline" (`t-body-m`), each count at 650 in its phrase's color. */
private fun counts(parts: List<CountPart>): LayoutElement {
    val spans = LayoutElementBuilders.Spannable.Builder().setMaxLines(1)
    fun span(text: String, weight: Int, color: LayoutColor, tabular: Boolean = false) =
        spans.addSpan(LayoutElementBuilders.SpanText.Builder().setText(text).setFontStyle(flexStyle(TilePlan.COUNTS_SP, weight, color, tabular)).build())
    parts.forEachIndexed { i, p ->
        if (i > 0) span(TilePlan.SEPARATOR, 450, TileColors.OnSurfaceVar)
        val color = when (p.kind) {
            CountKind.WORKING -> TileColors.WorkTx
            CountKind.IDLE -> TileColors.OnSurfaceVar
            CountKind.OFFLINE -> TileColors.OffTx
        }
        span("${p.n}", TilePlan.COUNT_WEIGHT, color, tabular = true)
        span(" ${p.kind.label}", 450, color)
    }
    return spans.build()
}

/** An attention title: a plain row, not a chip, so it does not read as a button (`t-label-m`). */
private fun titleRow(title: String): LayoutElement = row(
    dot(),
    spacer(width = DimensionBuilders.dp(10f)),
    flexText(title, TilePlan.TITLE_SP, 500, TileColors.OnSurface),
    verticalAlignment = LayoutElementBuilders.VERTICAL_ALIGN_CENTER,
)

/** An 8 dp `--attn` dot before an attention title. */
private fun dot(): LayoutElement = LayoutElementBuilders.Box.Builder()
    .setWidth(DimensionBuilders.dp(8f))
    .setHeight(DimensionBuilders.dp(8f))
    .setModifiers(
        ModifiersBuilders.Modifiers.Builder()
            .setBackground(
                ModifiersBuilders.Background.Builder()
                    .setColor(TileColors.Attn.argbProp())
                    .setCorner(ModifiersBuilders.Corner.Builder().setRadius(DimensionBuilders.dp(4f)).build())
                    .build(),
            )
            .build(),
    )
    .build()

/**
 * The ring (Tile.dc.html): one arc per state group (attention, working, idle, offline) on a
 * 280 degree horseshoe that starts between 7 and 8 o'clock and runs clockwise, stopping clear of
 * the edge button, with 4 degree gaps. Each arc grows from 0 to its length when the tile shows,
 * 140 ms after the one before, on the emphasized decelerate curve.
 */
private fun ring(groups: FleetGroups, hasData: Boolean): LayoutElement {
    val arc = LayoutElementBuilders.Arc.Builder()
        // 3 dp in from the bezel, 10 dp wide.
        .setModifiers(
            ModifiersBuilders.Modifiers.Builder()
                .setPadding(ModifiersBuilders.Padding.Builder().setAll(DimensionBuilders.dp(RING_INSET)).build())
                .build(),
        )
        .setAnchorAngle(DimensionBuilders.degrees(RING_START + GAP_DEG / 2f))
        .setAnchorType(LayoutElementBuilders.ARC_ANCHOR_START)
    val parts = listOf(
        groups.attention to TileColors.Attn,
        groups.working to TileColors.Work,
        groups.idle to TileColors.Idle,
        groups.offline to TileColors.Off,
    ).filter { it.first > 0 }
    val total = parts.sumOf { it.first }
    if (!hasData || total == 0) {
        arc.addContent(line(RING_SWEEP - GAP_DEG, TileColors.Surface, index = 0))
        return arc.build()
    }
    parts.forEachIndexed { i, (n, color) ->
        if (i > 0) arc.addContent(LayoutElementBuilders.ArcSpacer.Builder().setLength(DimensionBuilders.degrees(GAP_DEG)).setThickness(DimensionBuilders.dp(THICKNESS)).build())
        arc.addContent(line(RING_SWEEP * n / total - GAP_DEG, color, i))
    }
    return arc.build()
}

private fun line(length: Float, color: LayoutColor, index: Int): LayoutElementBuilders.ArcLine {
    val len = length.coerceAtLeast(0.5f)
    val sweep = AnimationParameterBuilders.AnimationSpec.Builder()
        .setAnimationParameters(
            AnimationParameterBuilders.AnimationParameters.Builder()
                .setDurationMillis(SWEEP_MS)
                .setDelayMillis(index * STAGGER_MS)
                .setEasing(AnimationParameterBuilders.Easing.cubicBezier(0.05f, 0.7f, 0.1f, 1f))
                .build(),
        )
        .build()
    return LayoutElementBuilders.ArcLine.Builder()
        .setLength(DimensionBuilders.DegreesProp.Builder(len).setDynamicValue(DynamicFloat.animate(0f, len, sweep)).build())
        .setLayoutConstraintsForDynamicLength(
            DimensionBuilders.AngularLayoutConstraint.Builder(len)
                .setAngularAlignment(LayoutElementBuilders.ANGULAR_ALIGNMENT_START)
                .build(),
        )
        .setThickness(DimensionBuilders.dp(THICKNESS))
        .setColor(color.argbProp())
        .setStrokeCap(LayoutElementBuilders.STROKE_CAP_ROUND)
        .build()
}

private fun LayoutColor.argbProp(): ColorBuilders.ColorProp = ColorBuilders.argb(staticArgb)

/** The tile's palette: the [RmngColors] tokens it draws, as layout colors. */
internal object TileColors {
    private fun of(c: androidx.compose.ui.graphics.Color) = LayoutColor(c.toArgb())
    val Mine = of(RmngColors.Mine)
    val OnMine = of(RmngColors.OnMine)
    val WaitTx = of(RmngColors.WaitTx)
    val Attn = of(RmngColors.Attn)
    val AttnHi = of(RmngColors.AttnHi)
    val AttnTx = of(RmngColors.AttnTx)
    val Work = of(RmngColors.Work)
    val WorkTx = of(RmngColors.WorkTx)
    val Idle = of(RmngColors.Idle)
    val Off = of(RmngColors.Off)
    val OffTx = of(RmngColors.OffTx)
    val Surface = of(RmngColors.Surface)
    val OnSurface = of(RmngColors.OnSurface)
    val OnSurfaceVar = of(RmngColors.OnSurfaceVar)
}

/** The horseshoe: 280 degrees from 220 (between 7 and 8 o'clock), clockwise. */
private const val RING_START = 220f
private const val RING_SWEEP = 280f
private const val GAP_DEG = 4f
private const val THICKNESS = TilePlan.RING_THICKNESS
private const val RING_INSET = TilePlan.RING_INSET
private const val SWEEP_MS = 1000L
private const val STAGGER_MS = 140L

/** One attention title fits above the edge button at this size: the app's fleet screen lists the rest. */
private const val TILE_TITLES = 1
