package dev.rmng.watch.wear.complication

import android.app.PendingIntent
import android.content.Context
import android.graphics.drawable.Icon
import androidx.compose.ui.graphics.toArgb
import androidx.wear.watchface.complications.data.ColorRamp
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationText
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.data.WeightedElementsComplicationData
import dev.rmng.watch.wear.DeepLink
import dev.rmng.watch.wear.R
import dev.rmng.watch.wear.core.AttentionLead
import dev.rmng.watch.wear.core.FleetGroups
import dev.rmng.watch.wear.core.Format
import dev.rmng.watch.wear.core.GlanceModel
import dev.rmng.watch.wear.ui.theme.RmngColors

/**
 * The complication data for a [GlanceModel], one builder per supported type. Every type counts
 * the clones that need the operator as the tile does ([FleetGroups.attention]), and a tap opens
 * the first of them, or sends [DeepLink.ACTION_OPEN_ATTENTION] when none does.
 *
 * - SHORT_TEXT: the count, titled "need".
 * - RANGED_VALUE: working clones out of the live ones, as a blue arc, with the count as text.
 * - WEIGHTED_ELEMENTS: the fleet ring, one segment per group in the tile's order and colors.
 * - LONG_TEXT: the first clone's title, titled "2 need you", or "Nothing needs you" titled
 *   with the counts.
 */
object AttentionComplication {
    /** The types the manifest's SUPPORTED_TYPES lists, in the same order. */
    val TYPES = listOf(
        ComplicationType.SHORT_TEXT,
        ComplicationType.RANGED_VALUE,
        ComplicationType.WEIGHTED_ELEMENTS,
        ComplicationType.LONG_TEXT,
    )

    /** The face editor's sample: 2 need you, 3 working, 3 idle, 1 offline. */
    val PREVIEW = GlanceModel(
        hasData = true,
        attention = 2,
        working = 3,
        idle = 3,
        total = 9,
        titles = listOf("Fix login redirect"),
        groups = FleetGroups(attention = 2, working = 3, idle = 3, offline = 1),
        lead = AttentionLead("preview", "Fix login redirect", oneWaiting = false),
    )

    /** The short, ranged and weighted title. A weighted title takes at most 7 characters. */
    const val TITLE = "need"

    /**
     * Its own request code. A PendingIntent with the same code and the same DeepLink action
     * would otherwise share this one and replace its extras.
     */
    const val TAP_REQUEST = 0x4154

    fun data(context: Context, type: ComplicationType, g: GlanceModel, tap: Boolean = true): ComplicationData? {
        val action = if (tap) tapAction(context, g) else null
        val icon = MonochromaticImage.Builder(Icon.createWithResource(context, R.drawable.ic_tile)).build()
        val description = plain(Words.description(type, g))
        return when (type) {
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(plain(Words.count(g)), description)
                .setTitle(plain(TITLE))
                .setMonochromaticImage(icon)
                .setTapAction(action)
                .build()
            ComplicationType.RANGED_VALUE -> {
                val max = maxOf(g.live, 1).toFloat()
                val working = g.groups.working.toFloat().coerceAtMost(max)
                RangedValueComplicationData.Builder(working, 0f, max, description)
                    .setText(plain(Words.count(g)))
                    .setTitle(plain(TITLE))
                    .setMonochromaticImage(icon)
                    // `--work` to `--work-tx`: the working color of the fleet ring.
                    .setColorRamp(ColorRamp(intArrayOf(RmngColors.Work.toArgb(), RmngColors.WorkTx.toArgb()), true))
                    .setTapAction(action)
                    .build()
            }
            ComplicationType.WEIGHTED_ELEMENTS -> WeightedElementsComplicationData.Builder(elements(g), description)
                .setText(plain(Words.count(g)))
                .setTitle(plain(TITLE))
                .setMonochromaticImage(icon)
                .setTapAction(action)
                .build()
            ComplicationType.LONG_TEXT -> LongTextComplicationData.Builder(plain(Words.longText(g)), description)
                .setTitle(plain(Words.longTitle(g)))
                .setMonochromaticImage(icon)
                .setTapAction(action)
                .build()
            else -> null
        }
    }

    /**
     * The fleet ring's segments: needs you, working, idle and offline, weighted by clone count.
     * An empty group has no segment, since a weight must be over 0. With no data or no clones
     * it is one grey segment, as the tile's empty ring is, because an empty list would mark
     * the data as a placeholder.
     */
    fun elements(g: GlanceModel): List<WeightedElementsComplicationData.Element> {
        val parts = if (!g.hasData) emptyList() else listOf(
            g.groups.attention to RmngColors.Attn,
            g.groups.working to RmngColors.Work,
            g.groups.idle to RmngColors.Idle,
            g.groups.offline to RmngColors.Off,
        ).filter { it.first > 0 }
        if (parts.isEmpty()) return listOf(WeightedElementsComplicationData.Element(1f, RmngColors.Surface.toArgb()))
        return parts.map { (n, color) -> WeightedElementsComplicationData.Element(n.toFloat(), color.toArgb()) }
    }

    /**
     * Opens the first clone that needs the operator, with its one waiting session. With none, it
     * sends [DeepLink.ACTION_OPEN_ATTENTION], which the app resolves when it opens.
     */
    fun tapAction(context: Context, g: GlanceModel): PendingIntent {
        val lead = g.lead
        val intent = if (lead != null) DeepLink.openClone(context, lead.id, lead.oneWaiting) else DeepLink.openAttention(context)
        return PendingIntent.getActivity(context, TAP_REQUEST, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun plain(s: String): ComplicationText = PlainComplicationText.Builder(s).build()

    /** The complication's words, shown and spoken. */
    object Words {
        const val NO_DATA = "RMNG has no data yet"

        /** The count, or "?" before the first summary. */
        fun count(g: GlanceModel): String = if (g.hasData) g.groups.attention.toString() else "?"

        /** "No clones need you", "1 clone needs you", "2 clones need you". */
        fun needYou(n: Int): String = when (n) {
            0 -> "No clones need you"
            1 -> "1 clone needs you"
            else -> "$n clones need you"
        }

        /** "2 working · 3 idle · 1 offline", as the tile's counts line: offline only when there are any. */
        fun split(groups: FleetGroups, separator: String = Format.SEP): String = buildList {
            add("${groups.working} working")
            add("${groups.idle} idle")
            if (groups.offline > 0) add("${groups.offline} offline")
        }.joinToString(separator)

        /** The long text: the first clone's title, or a line that says there is none. */
        fun longText(g: GlanceModel): String = when {
            !g.hasData -> "No data yet"
            else -> g.lead?.title ?: "Nothing needs you"
        }

        /** Over the long text: "2 need you", the counts when nothing does, "RMNG" with no data. */
        fun longTitle(g: GlanceModel): String {
            val n = g.groups.attention
            return when {
                !g.hasData -> "RMNG"
                g.lead == null -> split(g.groups)
                n == 1 -> "1 needs you"
                else -> "$n need you"
            }
        }

        /** What each type shows, as one sentence for a screen reader. */
        fun description(type: ComplicationType, g: GlanceModel): String {
            if (!g.hasData) return NO_DATA
            val n = g.groups.attention
            return when (type) {
                ComplicationType.RANGED_VALUE -> "${needYou(n)}, ${g.groups.working} of ${g.live} working"
                ComplicationType.WEIGHTED_ELEMENTS -> "${needYou(n)}, ${split(g.groups, ", ")}"
                ComplicationType.LONG_TEXT -> g.lead?.let { lead ->
                    when (n) {
                        1 -> "${lead.title} needs you"
                        2 -> "${lead.title} and 1 more clone need you"
                        else -> "${lead.title} and ${n - 1} more clones need you"
                    }
                } ?: "${needYou(0)}, ${split(g.groups, ", ")}"
                else -> needYou(n)
            }
        }
    }
}
