package dev.rmng.watch.wear.tile

import android.graphics.Paint
import android.graphics.Typeface
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.core.AttentionLead
import dev.rmng.watch.wear.core.FleetGroups
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * How the tile's top line reads the age of the stored summary: "Just now", "4m ago", "2h ago",
 * "3d ago". The tile draws it from a dynamic time expression, so it counts up between tile
 * updates. [text] is the same reading in Kotlin: the static fallback and the tests use it.
 */
object TileAge {
    /**
     * From this age on the line turns amber: the watch stored no summary for half an hour. The
     * phone pushes only changed summaries, so a quiet fleet also gets there.
     */
    const val STALE_MINUTES = 30

    const val JUST_NOW = "Just now"

    /** The widest texts the line takes, one per form. The layout reserves the widest. */
    val SHAPES = listOf(JUST_NOW, "00m ago", "00h ago", "000d ago")

    /** The line at [ageMs]. A negative age (a clock set back) reads as just now. */
    fun text(ageMs: Long): String {
        val minutes = ageMs / MINUTE_MS
        return when {
            minutes < 1 -> JUST_NOW
            minutes < 60 -> "${minutes}m ago"
            minutes < 24 * 60 -> "${minutes / 60}h ago"
            else -> "${minutes / (24 * 60)}d ago"
        }
    }

    fun stale(ageMs: Long): Boolean = ageMs / MINUTE_MS >= STALE_MINUTES

    private const val MINUTE_MS = 60_000L
}

/** What a tap on the tile's main area opens in the app. */
sealed interface TileTap {
    /** The fleet: no clone needs the operator. */
    data object Fleet : TileTap

    /** The one clone that needs the operator, and its waiting session when it has exactly one. */
    data class Clone(val id: String, val openWaiting: Boolean) : TileTap

    /** The first of the clones that need the operator, as the app orders them. */
    data object Attention : TileTap
}

/** The tile's edge button. */
sealed interface TileButton {
    /** Opens the app at the fleet. */
    data object Open : TileButton

    /** Sends "continue" to the first clone that needs the operator, after a countdown ([QuickSendActivity]). */
    data class Continue(val cloneId: String) : TileButton
}

/** Where the tile's two tap targets go, from the stored summary. */
data class TileTargets(val main: TileTap, val button: TileButton) {
    companion object {
        fun of(summary: WatchSummary?): TileTargets {
            if (summary == null) return TileTargets(TileTap.Fleet, TileButton.Open)
            val lead = AttentionLead.of(summary) ?: return TileTargets(TileTap.Fleet, TileButton.Open)
            val main = if (summary.attentionClones().size == 1) TileTap.Clone(lead.id, lead.oneWaiting) else TileTap.Attention
            return TileTargets(main, TileButton.Continue(lead.id))
        }
    }
}

/** One count of the tile's counts line: "4 working". */
enum class CountKind(val label: String) { WORKING("working"), IDLE("idle"), OFFLINE("offline") }

data class CountPart(val kind: CountKind, val n: Int)

/** Measures text, in dp, at a font size in sp and a weight, at the screen's font scale. */
fun interface TextWidth {
    fun of(text: String, sizeSp: Float, weight: Int): Float
}

/**
 * Where the tile's texts go on one screen at one font scale (Tile.dc.html).
 *
 * The top line is the age of the stored summary ([TileAge]), where the artboard has "RMNG". It
 * starts 20 dp down the artboard, scaled, or lower when its widest text would reach the ring.
 * The count is sized in dp, as Wear Material 3 sizes its numerals: 84 dp on the 228 dp
 * artboard, scaled to the screen, and smaller (72, then 60) when the rest does not fit above
 * the edge button. Its ink starts 42 dp down the artboard, scaled, or lower when a larger font
 * scale brings the top line down to it. Under it a column of sp text stacks
 * "need you", the counts line and one attention title, so a larger font scale pushes them
 * down and they never overlap. The counts line breaks between counts where the round screen
 * is too narrow for it, and the title is left out when it does not fit above the edge button.
 */
data class TilePlan(
    /** The top of the age line's text box, dp. */
    val ageTop: Float,
    /** The widest text the age line takes: it reserves this width. */
    val agePattern: String,
    /** The count's font size, dp. */
    val countDp: Float,
    /** The top of the count's text box, dp. */
    val countTop: Float,
    /** The top of the column under the count, dp. */
    val belowTop: Float,
    /** Gaps in the column: under "need you", and over the title. */
    val needGap: Float,
    val titleGap: Float,
    /** The counts line, broken into lines. */
    val lines: List<List<CountPart>>,
    /** The attention title, when it fits above the edge button. */
    val title: String?,
    /** The title's width: the round screen's width at its height, inside the ring. */
    val titleWidth: Float,
) {
    companion object {
        /**
         * The plan for a [w] by [h] dp round screen at [fontScale]: [groups] for the counts
         * line and [titles] of the clones that need the operator.
         */
        fun of(w: Float, h: Float, fontScale: Float, groups: FleetGroups, titles: List<String>, width: TextWidth): TilePlan {
            val fs = fontScale.takeIf { it > 0f } ?: 1f
            val k = h / ARTBOARD_DP
            val center = h / 2f
            val textRadius = minOf(w, h) / 2f - RING_INSET - RING_THICKNESS - TEXT_CLEAR
            fun chord(top: Float, bottom: Float): Float {
                val dy = max(abs(top - center), abs(bottom - center))
                return 2f * sqrt((textRadius * textRadius - dy * dy).coerceAtLeast(0f))
            }
            fun lineHeight(sizeSp: Float) = sizeSp * LINE * fs
            val limit = h - OPEN_DP - OPEN_CLEAR
            val parts = buildList {
                add(CountPart(CountKind.WORKING, groups.working))
                add(CountPart(CountKind.IDLE, groups.idle))
                if (groups.offline > 0) add(CountPart(CountKind.OFFLINE, groups.offline))
            }
            val countsLine = lineHeight(COUNTS_SP)
            val needGap = NEED_GAP * k
            val titleGap = TITLE_GAP * k

            // The age line's ink, from the top of its digits, stays inside the ring's inner edge.
            val agePattern = TileAge.SHAPES.maxBy { width.of(it, AGE_SP, AGE_WEIGHT) }
            val ageHalf = width.of(agePattern, AGE_SP, AGE_WEIGHT) / FIT / 2f
            val ringInner = minOf(w, h) / 2f - RING_INSET - RING_THICKNESS - AGE_CLEAR
            val inkBelowTop = (ASCENT - CAP) * AGE_SP * fs
            val highestInk = center - sqrt((ringInner * ringInner - ageHalf * ageHalf).coerceAtLeast(0f))
            val ageTop = max(RMNG_TOP * k, highestInk - inkBelowTop)

            // The age line is sp text: the count's ink stays clear of its baseline.
            val ageBaseline = ageTop + ASCENT * AGE_SP * fs
            val inkTop = max(COUNT_INK_TOP * k, ageBaseline + RMNG_CLEAR)

            fun attempt(countArtboard: Float, keepAll: Boolean): TilePlan? {
                val size = countArtboard * k
                val belowTop = inkTop + COUNT_INK * size + BELOW_GAP * k
                var y = belowTop + lineHeight(NEED_SP) + needGap
                val lines = breakCounts(parts, y, countsLine, ::chord, width)
                val shown = if (keepAll) {
                    if (y + lines.size * countsLine > limit) return null
                    lines
                } else {
                    lines.take(((limit - y) / countsLine).toInt().coerceIn(0, lines.size))
                }
                y += shown.size * countsLine
                val titleTop = y + titleGap
                val titleBottom = titleTop + lineHeight(TITLE_SP)
                val title = titles.firstOrNull()?.takeIf { titleBottom <= limit }
                return TilePlan(
                    ageTop = ageTop,
                    agePattern = agePattern,
                    countDp = size,
                    countTop = inkTop - COUNT_TOP_TO_INK * size,
                    belowTop = belowTop,
                    needGap = needGap,
                    titleGap = titleGap,
                    lines = shown,
                    title = title,
                    titleWidth = chord(titleTop, titleBottom),
                )
            }

            for (count in COUNT_SIZES) attempt(count, keepAll = true)?.let { return it }
            return attempt(COUNT_SIZES.last(), keepAll = false)!!
        }

        /**
         * Breaks [parts] into lines joined by " · ", each as wide as the screen allows at its
         * height, from [top] down, [lineHeight] apart.
         */
        private fun breakCounts(
            parts: List<CountPart>,
            top: Float,
            lineHeight: Float,
            chord: (Float, Float) -> Float,
            width: TextWidth,
        ): List<List<CountPart>> {
            val out = ArrayList<List<CountPart>>()
            var line = ArrayList<CountPart>()
            var lineWidth = 0f
            val sep = width.of(SEPARATOR, COUNTS_SP, 450)
            for (p in parts) {
                val pw = width.of("${p.n}", COUNTS_SP, COUNT_WEIGHT) + width.of(" ${p.kind.label}", COUNTS_SP, 450)
                val y = top + out.size * lineHeight
                val room = chord(y, y + lineHeight) * FIT
                if (line.isNotEmpty() && lineWidth + sep + pw > room) {
                    out += line
                    line = ArrayList()
                    lineWidth = 0f
                }
                lineWidth += if (line.isEmpty()) pw else sep + pw
                line += p
            }
            if (line.isNotEmpty()) out += line
            return out
        }

        /** Tile.dc.html is drawn for a 228 dp screen. */
        const val ARTBOARD_DP = 228f

        /** "RMNG" (`t-title-s`) from 20 dp down the artboard. The count's ink stays 6 dp under its baseline. */
        const val RMNG_TOP = 20f
        const val RMNG_SP = 14f
        const val RMNG_CLEAR = 6f

        /** The age line in RMNG's place (`t-label-s`). Its ink stays 2 dp inside the ring. */
        const val AGE_SP = 13f
        const val AGE_WEIGHT = 500
        const val AGE_CLEAR = 2f

        /** The count's ink: from 42 dp down the artboard, 0.726 em tall, 0.2 em under its text's top. */
        const val COUNT_INK_TOP = 42f
        const val COUNT_INK = 61f / 84f
        const val COUNT_TOP_TO_INK = 0.2f

        /** The count's sizes on the artboard, largest first. */
        val COUNT_SIZES = listOf(84f, 72f, 60f)

        /** "need you" 4 dp under the count's ink, the counts 4 dp under that, the title 8 dp lower. */
        const val BELOW_GAP = 4f
        const val NEED_GAP = 4f
        const val TITLE_GAP = 8f

        /** Type sizes, sp: "need you" `t-title-m`, the counts `t-body-m`, the title `t-label-m`. */
        const val NEED_SP = 16f
        const val COUNTS_SP = 14f
        const val TITLE_SP = 15f
        const val COUNT_WEIGHT = 650

        /** A line of Roboto Flex, as a share of its size: ascent and descent, the ascent alone, a digit's height. */
        const val LINE = 1.2f
        const val ASCENT = 0.95f
        const val CAP = 0.71f

        /** The ring: 3 dp in from the bezel, 10 dp wide. Text stays 4 dp inside it. */
        const val RING_INSET = 3f
        const val RING_THICKNESS = 10f
        const val TEXT_CLEAR = 4f

        /** The tile's edge button (Open or Continue): 46 dp tall, 3 dp off the bottom. Text ends 2 dp over it. */
        const val OPEN_DP = 49f
        const val OPEN_CLEAR = 2f

        /** Measured widths get 2% of slack: the renderer's text may set a little wider. */
        const val FIT = 0.98f

        const val SEPARATOR = " · "
    }
}

/**
 * Measures with the system face at the tile's settings: Roboto Flex at width 110 and the
 * weight asked for, 0.4 sp tracking, at [fontScale].
 */
class PaintWidth(private val fontScale: Float) : TextWidth {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("roboto-flex", Typeface.NORMAL) }

    override fun of(text: String, sizeSp: Float, weight: Int): Float {
        // At 1 px per dp: the width comes out in dp.
        paint.textSize = sizeSp * fontScale
        paint.letterSpacing = 0.4f / sizeSp
        // Ignored by a face without these axes.
        paint.setFontVariationSettings("'wght' $weight, 'wdth' 110")
        return paint.measureText(text)
    }
}
