package dev.rmng.watch.phone.widget

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.rmng.watch.phone.AttentionText
import dev.rmng.watch.phone.FleetSnapshot
import dev.rmng.watch.phone.RingKind
import dev.rmng.watch.shared.FleetCounts
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * What the home screen widget draws: the ring's segments in ring order, the counts, and when
 * the phone stored the summary. [counts] is null before the first summary, and the ring then
 * shows only its track.
 */
data class WidgetModel(
    val ring: List<RingKind>,
    val counts: FleetCounts?,
    /** "as of 14:32", or null when the save time is unknown. */
    val asOf: String?,
    /** The label under the dash when there is no summary: "not set up" or "no summary". */
    val empty: String,
) {
    /** The counts outside the ring: working, idle, and offline when any clone is. */
    val parts: List<Part>
        get() = counts?.let { c ->
            listOfNotNull(
                Part(c.working, "working", RingKind.WORKING),
                Part(c.idle, "idle", RingKind.IDLE),
                Part(c.offline, "offline", RingKind.OFFLINE).takeIf { c.offline > 0 },
            )
        }.orEmpty()

    /** The widget's spoken description. */
    val description: String
        get() = buildString {
            append(counts?.let { "RMNG fleet: ${AttentionText.counts(it)}" } ?: "RMNG fleet: $empty")
            if (asOf != null) append(", $asOf")
        }

    /** "4 working": a count and its word, colored as [kind]'s text. */
    data class Part(val count: Int, val word: String, val kind: RingKind) {
        val text: String get() = "$count $word"
    }

    companion object {
        /** Between the parts of the counts line. */
        const val DOT = " · "

        /** [configured] is whether the phone has a server URL. [stamp] formats the save time. */
        fun of(fleet: FleetSnapshot?, configured: Boolean, stamp: (Long) -> String): WidgetModel = WidgetModel(
            ring = fleet?.clones.orEmpty().map { it.kind },
            counts = fleet?.counts,
            asOf = fleet?.savedAt?.let { "as of ${stamp(it)}" },
            empty = if (configured) "no summary" else "not set up",
        )
    }
}

/**
 * The time a summary was stored, as short as the distance from [now] allows: "14:32" the same
 * day, "Mon 14:32" within the last 6 days, else "Nov 28". The widget redraws at least hourly,
 * so the day part catches up within an hour of midnight.
 */
object WidgetClock {
    fun stamp(at: Long, now: Long, zone: ZoneId, locale: Locale, h24: Boolean): String {
        val then = Instant.ofEpochMilli(at).atZone(zone)
        val days = ChronoUnit.DAYS.between(then.toLocalDate(), Instant.ofEpochMilli(now).atZone(zone).toLocalDate())
        val time = if (h24) "H:mm" else "h:mm a"
        val pattern = when {
            days <= 0 -> time
            days < 7 -> "EEE $time"
            else -> "MMM d"
        }
        return DateTimeFormatter.ofPattern(pattern, locale).format(then)
    }
}

/** The three arrangements of the widget, picked by its size. */
enum class WidgetLayout {
    /** The ring with the count inside, and the time under it. */
    SMALL,

    /** The ring on the left, the counts and the time on the right. */
    WIDE,

    /** The ring, then the counts line, then the time, as on the app's hero card. */
    LARGE,
    ;

    companion object {
        fun of(size: DpSize): WidgetLayout = when {
            size.width >= 200.dp && size.width >= size.height * 1.5f -> WIDE
            size.height >= 190.dp && size.width >= 160.dp -> LARGE
            else -> SMALL
        }
    }
}

/**
 * The widths in dp of the text outside the ring, at its base size and font scale 1: [time] of
 * the time line, [line] of the counts line, [row] of the widest count row. 0 for text the
 * widget does not show.
 */
data class TextWidths(val time: Float = 0f, val line: Float = 0f, val row: Float = 0f, val rows: Int = 0)

/**
 * The layout, the ring's diameter in dp, and [text], the factor on the base sizes of the text
 * outside the ring. [text] is 1 unless the font scale would push that text out of the widget.
 */
data class WidgetGeometry(val layout: WidgetLayout, val ring: Float, val text: Float = 1f) {
    /** The stroke of a segment. Thicker for its size than the app's hero ring, to read at a glance. */
    val stroke: Float get() = ring * STROKE

    /** The count inside the ring. Text inside the ring is in dp: it scales with the ring. */
    val number: Float get() = ring * NUMBER

    /** "need you" under the count. */
    val label: Float get() = (ring * LABEL).coerceIn(9f, 14f)

    companion object {
        const val PAD = 12f
        const val STROKE = 0.07f
        const val NUMBER = 0.34f
        const val LABEL = 0.11f

        /** The base sizes, in sp, of the count rows and of the time line. */
        const val COUNT_SP = 13f
        const val TIME_SP = 11f

        /** A line's height per sp of its text, with the font's padding. */
        const val LINE = 1.34f

        /** The gaps above the time line, and above the counts line in the large layout. */
        const val TIME_GAP = 4f
        const val ROWS_GAP = 6f
        const val LARGE_GAPS = 12f

        /** The gap between the ring and the counts in the wide layout. */
        const val WIDE_GAP = 16f

        const val MIN_RING = 48f
        const val MAX_RING = 200f

        /**
         * For a widget of [size] whose outside text is [widths] wide, at [fontScale]. An unknown
         * size, before the host reports one, is the 2 by 2 default.
         */
        fun of(size: DpSize, widths: TextWidths, fontScale: Float = 1f): WidgetGeometry {
            val w = size.width.value.takeIf { it.isFinite() && it > 0f } ?: DEFAULT
            val h = size.height.value.takeIf { it.isFinite() && it > 0f } ?: DEFAULT
            val time = widths.time > 0f
            val timeHeight = if (time) TIME_SP * LINE * fontScale else 0f
            return when (val layout = WidgetLayout.of(DpSize(w.dp, h.dp))) {
                WidgetLayout.SMALL -> {
                    val k = fit(w - 2 * PAD, widths.time * fontScale)
                    val ring = minOf(w, h - if (time) TIME_GAP + timeHeight * k else 0f) - 2 * PAD
                    WidgetGeometry(layout, ring.coerceIn(MIN_RING, MAX_RING), k)
                }
                WidgetLayout.WIDE -> {
                    val ring = minOf(h - 2 * PAD, w * 0.45f).coerceIn(MIN_RING, MAX_RING)
                    val width = w - 2 * PAD - ring - WIDE_GAP
                    val gaps = if (time && widths.rows > 0) ROWS_GAP else 0f
                    val height = widths.rows * COUNT_SP * LINE * fontScale + timeHeight
                    val k = minOf(fit(width, maxOf(widths.row, widths.time) * fontScale), fit(h - 2 * PAD - gaps, height))
                    WidgetGeometry(layout, ring, k)
                }
                WidgetLayout.LARGE -> {
                    val k = fit(w - 2 * PAD, maxOf(widths.line, widths.time) * fontScale)
                    val lines = (if (widths.line > 0f) COUNT_SP * LINE * fontScale else 0f) + timeHeight
                    val ring = minOf(w - 2 * PAD, h - 2 * PAD - LARGE_GAPS - lines * k)
                    WidgetGeometry(layout, ring.coerceIn(MIN_RING, MAX_RING), k)
                }
            }
        }

        /** The factor that fits [needed] into [room], at most 1. */
        private fun fit(room: Float, needed: Float): Float = if (needed <= room || needed <= 0f) 1f else (room / needed).coerceAtLeast(0.5f)

        private const val DEFAULT = 110f
    }
}
