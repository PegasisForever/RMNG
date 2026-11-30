package dev.rmng.watch.wear.tile

import androidx.compose.ui.unit.dp
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.SessionCounts
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.core.FleetGroups
import dev.rmng.watch.wear.ui.keyGrid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class TilePlanTest {
    /** Roboto Flex at width 110 averages about 0.42 em a character on the counts line (TOKENS.md: 353 px for its 30 characters at 28 px). */
    private fun width(fontScale: Float) = TextWidth { text, size, _ -> text.length * 0.42f * size * fontScale }

    private val groups = FleetGroups(attention = 2, working = 4, idle = 2, offline = 1)
    private val titles = listOf("Fix login redirect")

    /** The bottom of the column under the count, as the plan estimates it. */
    private fun bottom(p: TilePlan, fontScale: Float): Float {
        var y = p.belowTop + TilePlan.NEED_SP * TilePlan.LINE * fontScale + p.needGap + p.lines.size * TilePlan.COUNTS_SP * TilePlan.LINE * fontScale
        if (p.title != null) y += p.titleGap + TilePlan.TITLE_SP * TilePlan.LINE * fontScale
        return y
    }

    @Test fun theLargeScreenShowsTheArtboard() {
        val p = TilePlan.of(227f, 227f, 1f, groups, titles, width(1f))
        assertEquals(84f * 227f / 228f, p.countDp, 0.01f)
        assertEquals(1, p.lines.size)
        assertEquals("Fix login redirect", p.title)
    }

    @Test fun theSmallScreenBreaksTheCountsAndKeepsClearOfOpen() {
        val p = TilePlan.of(192f, 192f, 1f, groups, titles, width(1f))
        assertEquals(2, p.lines.size)
        assertEquals(3, p.lines.sumOf { it.size })
        assertTrue(bottom(p, 1f) <= 192f - TilePlan.OPEN_DP)
    }

    @Test fun aLargerFontPushesTheTitleOutNotIntoOpen() {
        for (size in listOf(227f, 192f)) {
            val p = TilePlan.of(size, size, 1.24f, groups, titles, width(1.24f))
            assertNull(p.title)
            assertTrue("$size: ${bottom(p, 1.24f)}", bottom(p, 1.24f) <= size - TilePlan.OPEN_DP)
        }
    }

    @Test fun eachCountsLineFitsTheScreenAtItsHeight() {
        val p = TilePlan.of(192f, 192f, 1.24f, groups, titles, width(1.24f))
        assertTrue(p.lines.isNotEmpty())
        assertTrue(p.lines.all { it.isNotEmpty() })
    }

    /**
     * The age line's widest text, at the top of its digits, stays inside the ring on both
     * screens and at a larger font, and the count's ink stays under its baseline.
     */
    @Test fun theAgeLineStaysInsideTheRingAndAboveTheCount() {
        for (size in listOf(227f, 192f)) for (fs in listOf(1f, 1.24f, 1.6f)) {
            val m = width(fs)
            val p = TilePlan.of(size, size, fs, groups, titles, m)
            val half = m.of(p.agePattern, TilePlan.AGE_SP, TilePlan.AGE_WEIGHT) / 2f
            val inkTop = p.ageTop + (TilePlan.ASCENT - TilePlan.CAP) * TilePlan.AGE_SP * fs
            val dy = size / 2f - inkTop
            val inner = size / 2f - TilePlan.RING_INSET - TilePlan.RING_THICKNESS
            assertTrue("$size at $fs: the age line reaches the ring", sqrt(dy * dy + half * half) <= inner)
            assertTrue("$size at $fs", p.ageTop >= TilePlan.RMNG_TOP * size / TilePlan.ARTBOARD_DP)
            val countInk = p.countTop + TilePlan.COUNT_TOP_TO_INK * p.countDp
            assertTrue("$size at $fs: the count meets the age line", countInk >= p.ageTop + TilePlan.ASCENT * TilePlan.AGE_SP * fs + TilePlan.RMNG_CLEAR - 0.01f)
        }
    }

    /** The default size keeps the artboard's place: only a wider age text moves it down. */
    @Test fun theAgeLineStandsWhereRmngStood() {
        val p = TilePlan.of(227f, 227f, 1f, groups, titles, width(1f))
        assertEquals(TilePlan.RMNG_TOP * 227f / 228f, p.ageTop, 0.01f)
        val wide = TilePlan.of(192f, 192f, 1.6f, groups, titles, width(1.6f))
        assertTrue(wide.ageTop > TilePlan.RMNG_TOP * 192f / 228f)
    }

    @Test fun theAgeLineReadsMinutesHoursAndDays() {
        val min = 60_000L
        assertEquals("Just now", TileAge.text(0))
        assertEquals("Just now", TileAge.text(59_999))
        assertEquals("Just now", TileAge.text(-5 * min))
        assertEquals("1m ago", TileAge.text(min))
        assertEquals("59m ago", TileAge.text(60 * min - 1))
        assertEquals("1h ago", TileAge.text(60 * min))
        assertEquals("23h ago", TileAge.text(24 * 60 * min - 1))
        assertEquals("2d ago", TileAge.text(2 * 24 * 60 * min + 5 * min))
        assertFalse(TileAge.stale(TileAge.STALE_MINUTES * min - 1))
        assertTrue(TileAge.stale(TileAge.STALE_MINUTES * min))
        // Every reading fits the widest form the line reserves room for.
        val widest = TileAge.SHAPES.maxOf { it.length }
        for (age in listOf(0L, 59 * min, 23 * 60 * min, 999L * 24 * 60 * min)) assertTrue(TileAge.text(age).length <= widest)
    }

    // --- Tap targets ---

    private fun summary(vararg attention: String) = WatchSummary(
        attention = attention.toList(),
        clones = listOf("we-142", "we-155", "we-160").map { CloneRow(it, state = CloneState.IDLE) },
    )

    @Test fun withNoCloneThatNeedsYouTheTileOpensTheFleet() {
        assertEquals(TileTargets(TileTap.Fleet, TileButton.Open), TileTargets.of(summary()))
        assertEquals(TileTargets(TileTap.Fleet, TileButton.Open), TileTargets.of(null))
    }

    @Test fun oneCloneThatNeedsYouOpensThatClone() {
        assertEquals(TileTargets(TileTap.Clone("we-155", openWaiting = false), TileButton.Continue("we-155")), TileTargets.of(summary("we-155")))
    }

    /** As the complication's tap does: its one waiting session opens with it. */
    @Test fun oneCloneWithOneWaitingSessionOpensThatSessionToo() {
        val waiting = summary("we-155").let { s -> s.copy(clones = s.clones.map { if (it.id == "we-155") it.copy(sessions = SessionCounts(waiting = 1)) else it }) }
        assertEquals(TileTap.Clone("we-155", openWaiting = true), TileTargets.of(waiting).main)
        val two = waiting.copy(clones = waiting.clones.map { if (it.id == "we-155") it.copy(sessions = SessionCounts(waiting = 2)) else it })
        assertEquals(TileTap.Clone("we-155", openWaiting = false), TileTargets.of(two).main)
    }

    /** Several: the app picks the first at open time, from its own fresh list. Continue goes to the first the tile shows. */
    @Test fun severalClonesThatNeedYouOpenTheFirstAndContinueTheFirst() {
        assertEquals(TileTargets(TileTap.Attention, TileButton.Continue("we-160")), TileTargets.of(summary("we-160", "we-142")))
        // An attention id with no clone row is skipped, as the counts skip it.
        assertEquals(TileTargets(TileTap.Clone("we-142", openWaiting = false), TileButton.Continue("we-142")), TileTargets.of(summary("gone", "we-142")))
    }
}

class KeyGridTest {
    @Test fun threeKeysStandInOneRow() {
        // The 228 dp screen's row: 188 dp plus one 4 dp gap.
        assertEquals(3, keyGrid(3, 191.2.dp).first)
        // The 41 mm screen's: three 50 dp keys.
        val (perRow, size) = keyGrid(3, 162.3.dp)
        assertEquals(3, perRow)
        assertTrue(size >= 48.dp)
    }

    @Test fun fourKeysStandTwoByTwoAt48Dp() {
        for (width in listOf(191.2.dp, 162.3.dp)) {
            val (perRow, size) = keyGrid(4, width)
            assertEquals(2, perRow)
            assertEquals(48.dp, size)
        }
    }
}
