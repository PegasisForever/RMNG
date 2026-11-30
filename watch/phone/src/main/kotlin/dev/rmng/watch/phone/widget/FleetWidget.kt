package dev.rmng.watch.phone.widget

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.PreviewSizeMode
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import androidx.glance.state.GlanceStateDefinition
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import dev.rmng.watch.phone.FleetSnapshot
import dev.rmng.watch.phone.MainActivity
import dev.rmng.watch.phone.RingKind
import dev.rmng.watch.phone.ui.RmngColors
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.ServerConfig
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.shared.WatchSummary
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The home screen widget "RMNG fleet": the fleet ring with the count of clones that need you,
 * the working, idle and offline counts, and when the phone stored the summary. A tap opens the
 * app. It shows the summary the attention stream last stored, as [WidgetUpdater] passes it on.
 */
class FleetWidget : GlanceAppWidget() {
    /** The ring is a bitmap sized to the widget, so each size the host reports gets its own. */
    override val sizeMode: SizeMode = SizeMode.Exact

    override val previewSizeMode: PreviewSizeMode = SizeMode.Responsive(PREVIEW_SIZES)

    /** The widget keeps no state of its own: it reads the summary cache and [WidgetFeed]. */
    override val stateDefinition: GlanceStateDefinition<*>? = null

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val configured = ServerConfig(context).load() != null
        val cached = SummaryCache(context).loadStamped().let { (summary, at) -> summary?.let { FleetSnapshot.of(it, at) } }
        provideContent {
            val fed by WidgetFeed.fleet.collectAsState()
            FleetWidgetContent(model(context, newest(fed, cached), configured))
        }
    }

    /** The sample fleet with no time line: a time in the picker would be a made-up one. */
    override suspend fun providePreview(context: Context, widgetCategory: Int) {
        provideContent { FleetWidgetContent(model(context, FleetSnapshot.of(Sample.summary), configured = true)) }
    }

    companion object {
        /** The picker's preview sizes: a 2 by 2, a 4 by 2 and a 3 by 3 widget. */
        val PREVIEW_SIZES = setOf(
            DpSize(130.dp, 130.dp),
            DpSize(260.dp, 120.dp),
            DpSize(200.dp, 220.dp),
        )

        /**
         * The newer of the fleet [WidgetUpdater] passed on and the cached one. The cached one is
         * newer when a change waited for the end of its minute and the service ended first.
         */
        fun newest(fed: FleetSnapshot?, cached: FleetSnapshot?): FleetSnapshot? = when {
            fed == null -> cached
            cached == null -> fed
            (cached.savedAt ?: 0L) > (fed.savedAt ?: 0L) -> cached
            else -> fed
        }

        fun model(context: Context, fleet: FleetSnapshot?, configured: Boolean, now: Long = System.currentTimeMillis()): WidgetModel {
            val h24 = DateFormat.is24HourFormat(context)
            return WidgetModel.of(fleet, configured) { at -> WidgetClock.stamp(at, now, ZoneId.systemDefault(), Locale.getDefault(), h24) }
        }
    }
}

/** Registers [FleetWidget] with the launcher. */
class FleetWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = FleetWidget()
}

/** The widget's content for [model], laid out for [LocalSize]. */
@Composable
fun FleetWidgetContent(model: WidgetModel) {
    val context = LocalContext.current
    val fontScale = context.resources.configuration.fontScale
    val widths = remember(model) { measure(model) }
    val geometry = WidgetGeometry.of(LocalSize.current, widths, fontScale)
    val k = geometry.text
    Box(
        GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .background(RmngColors.SurfaceLow)
            .cornerRadius(android.R.dimen.system_app_widget_background_radius)
            .semantics { contentDescription = model.description }
            .clickable(actionStartActivity<MainActivity>())
            .padding(WidgetGeometry.PAD.dp),
        contentAlignment = Alignment.Center,
    ) {
        when (geometry.layout) {
            WidgetLayout.SMALL -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Ring(model, geometry, fontScale)
                model.asOf?.let {
                    Spacer(GlanceModifier.height(WidgetGeometry.TIME_GAP.dp))
                    TimeLine(it, k)
                }
            }
            WidgetLayout.WIDE -> Row(verticalAlignment = Alignment.CenterVertically) {
                Ring(model, geometry, fontScale)
                Spacer(GlanceModifier.width(WidgetGeometry.WIDE_GAP.dp))
                Column {
                    for (part in model.parts) {
                        Row(verticalAlignment = Alignment.CenterVertically) { Part(part, k) }
                    }
                    model.asOf?.let {
                        if (model.parts.isNotEmpty()) Spacer(GlanceModifier.height(WidgetGeometry.ROWS_GAP.dp))
                        TimeLine(it, k)
                    }
                }
            }
            WidgetLayout.LARGE -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Ring(model, geometry, fontScale)
                if (model.parts.isNotEmpty()) {
                    Spacer(GlanceModifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        model.parts.forEachIndexed { i, part ->
                            if (i > 0) Words(WidgetModel.DOT, RmngColors.OnSurfaceVar, k)
                            Part(part, k)
                        }
                    }
                }
                model.asOf?.let {
                    Spacer(GlanceModifier.height(2.dp))
                    TimeLine(it, k)
                }
            }
        }
    }
}

/**
 * The widths of [model]'s text outside the ring, in dp at its base size and font scale 1, with
 * room to spare: the launcher may draw it in another font than this process measures. Bold for
 * every part, which is never narrower than the Medium words.
 */
private fun measure(model: WidgetModel): TextWidths {
    val bold = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textSize = WidgetGeometry.COUNT_SP
    }
    val plain = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = WidgetGeometry.TIME_SP }
    val parts = model.parts.map { it.text }
    return TextWidths(
        time = (model.asOf?.let(plain::measureText) ?: 0f) * SLACK,
        line = (if (parts.isEmpty()) 0f else bold.measureText(parts.joinToString(WidgetModel.DOT))) * SLACK,
        row = (parts.maxOfOrNull(bold::measureText) ?: 0f) * SLACK,
        rows = parts.size,
    )
}

private const val SLACK = 1.15f

/**
 * The ring with the needs-you count inside it. The text inside is sized in dp from the ring, so
 * it stays inside the ring at any [fontScale].
 */
@Composable
private fun Ring(model: WidgetModel, geometry: WidgetGeometry, fontScale: Float) {
    val context = LocalContext.current
    val density = context.resources.displayMetrics.density
    val px = (geometry.ring * density).roundToInt()
    val bitmap = remember(model.ring, px) { RingBitmap.draw(model.ring, px, geometry.stroke * density) }
    val needs = model.counts?.attention ?: 0
    Box(GlanceModifier.size(geometry.ring.dp), contentAlignment = Alignment.Center) {
        Image(ImageProvider(bitmap), contentDescription = null, modifier = GlanceModifier.fillMaxSize())
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                model.counts?.attention?.toString() ?: "-",
                style = TextStyle(
                    color = ColorProvider(
                        when {
                            needs > 0 -> RmngColors.AttnHi
                            model.counts == null -> RmngColors.OnSurfaceVar
                            else -> RmngColors.OnSurface
                        },
                    ),
                    fontSize = (geometry.number / fontScale).sp,
                    fontWeight = FontWeight.Bold,
                ),
                maxLines = 1,
            )
            Text(
                if (model.counts != null) "need you" else model.empty,
                style = TextStyle(
                    color = ColorProvider(if (needs > 0) RmngColors.AttnTx else RmngColors.OnSurfaceVar),
                    fontSize = (geometry.label / fontScale).sp,
                    fontWeight = FontWeight.Medium,
                ),
                maxLines = 1,
            )
        }
    }
}

/** "4 working": the count bold and the word Medium, both in the color of the part's state, as on the hero card. */
@Composable
private fun Part(part: WidgetModel.Part, k: Float) {
    val color = when (part.kind) {
        RingKind.WORKING -> RmngColors.WorkTx
        RingKind.OFFLINE -> RmngColors.OffTx
        else -> RmngColors.OnSurfaceVar
    }
    Text(
        part.count.toString(),
        style = TextStyle(color = ColorProvider(color), fontSize = (WidgetGeometry.COUNT_SP * k).sp, fontWeight = FontWeight.Bold),
        maxLines = 1,
    )
    Words(" ${part.word}", color, k)
}

@Composable
private fun Words(text: String, color: Color, k: Float) {
    Text(
        text,
        style = TextStyle(color = ColorProvider(color), fontSize = (WidgetGeometry.COUNT_SP * k).sp, fontWeight = FontWeight.Medium),
        maxLines = 1,
    )
}

@Composable
private fun TimeLine(text: String, k: Float) {
    Text(
        text,
        style = TextStyle(color = ColorProvider(RmngColors.OnSurfaceVar), fontSize = (WidgetGeometry.TIME_SP * k).sp),
        maxLines = 1,
    )
}

/** The picker preview's fleet. */
internal object Sample {
    val summary = WatchSummary(
        attention = listOf("a", "b"),
        clones = listOf(
            clone("a", CloneState.IDLE),
            clone("b", CloneState.OFFLINE),
            clone("c", CloneState.WORKING),
            clone("d", CloneState.WORKING),
            clone("e", CloneState.WORKING),
            clone("f", CloneState.WORKING),
            clone("g", CloneState.IDLE),
            clone("h", CloneState.IDLE),
            clone("i", CloneState.UNKNOWN),
            clone("j", CloneState.OFFLINE),
        ),
    )

    private fun clone(id: String, state: CloneState) = CloneRow(id, id, state)
}
