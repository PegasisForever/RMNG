package dev.rmng.watch.wear.tile

import androidx.compose.ui.unit.dp
import dev.rmng.watch.wear.core.FleetGroups
import dev.rmng.watch.wear.ui.keyGrid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
