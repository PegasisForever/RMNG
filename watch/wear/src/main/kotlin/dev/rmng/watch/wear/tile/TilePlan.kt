package dev.rmng.watch.wear.tile

import android.graphics.Paint
import android.graphics.Typeface
import dev.rmng.watch.wear.core.FleetGroups
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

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
 * The count is sized in dp, as Wear Material 3 sizes its numerals: 84 dp on the 228 dp
 * artboard, scaled to the screen, and smaller (72, then 60) when the rest does not fit above
 * Open. Its ink starts 42 dp down the artboard, scaled, or lower when a larger font scale
 * brings "RMNG" down to it. Under it a column of sp text stacks
 * "need you", the counts line and one attention title, so a larger font scale pushes them
 * down and they never overlap. The counts line breaks between counts where the round screen
 * is too narrow for it, and the title is left out when it does not fit above Open.
 */
data class TilePlan(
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
    /** The attention title, when it fits above Open. */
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

            // "RMNG" is sp text at an artboard height: the count's ink stays clear of its baseline.
            val rmngBaseline = RMNG_TOP * k + ASCENT * RMNG_SP * fs
            val inkTop = max(COUNT_INK_TOP * k, rmngBaseline + RMNG_CLEAR)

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

        /** A line of Roboto Flex, as a share of its size: ascent and descent, then the ascent alone. */
        const val LINE = 1.2f
        const val ASCENT = 0.95f

        /** The ring: 3 dp in from the bezel, 10 dp wide. Text stays 4 dp inside it. */
        const val RING_INSET = 3f
        const val RING_THICKNESS = 10f
        const val TEXT_CLEAR = 4f

        /** Open, the tile's edge button: 46 dp tall, 3 dp off the bottom. Text ends 2 dp over it. */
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
