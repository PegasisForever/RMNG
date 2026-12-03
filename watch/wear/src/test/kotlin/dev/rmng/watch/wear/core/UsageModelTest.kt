package dev.rmng.watch.wear.core

import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UsageModelTest {
    private val now = OffsetDateTime.parse("2026-12-01T12:00:00Z").toInstant().toEpochMilli()

    @Test fun paceIsTheShareOfTheWindowGone() {
        // Resets in 3.5 days: half the week is gone.
        assertEquals(50.0, UsageModel.pacePct("2026-12-05T00:00:00Z", UsageModel.WEEK_MS, now)!!, 0.001)
        // Resets in a week: nothing gone. Past the reset: clamped to 100.
        assertEquals(0.0, UsageModel.pacePct("2026-12-08T12:00:00Z", UsageModel.WEEK_MS, now)!!, 0.001)
        assertEquals(100.0, UsageModel.pacePct("2026-11-30T12:00:00Z", UsageModel.WEEK_MS, now)!!, 0.001)
        assertNull(UsageModel.pacePct(null, UsageModel.WEEK_MS, now))
        assertNull(UsageModel.pacePct("soon", UsageModel.WEEK_MS, now))
    }

    @Test fun theOtherAccountsGoByUseHighestFirst() {
        val d7 = listOf(74.0, 93.0, null, 12.0, 93.0, 41.0)
        // The selected one (0) is left out, the tie keeps its order, no reading goes last.
        assertEquals(listOf(1, 4, 5, 3, 2), UsageModel.othersByUse(d7, selected = 0))
        assertEquals(listOf(4, 0, 5, 3, 2), UsageModel.othersByUse(d7, selected = 1))
        assertEquals(emptyList<Int>(), UsageModel.othersByUse(listOf(50.0), selected = 0))
    }

    @Test fun levels() {
        assertEquals(UsageLevel.OK, UsageModel.level(69.9))
        assertEquals(UsageLevel.HIGH, UsageModel.level(70.0))
        assertEquals(UsageLevel.FULL, UsageModel.level(90.0))
        assertEquals(UsageLevel.OK, UsageModel.level(null))
    }

    @Test fun shortResetLabels() {
        val utc = ZoneOffset.UTC
        assertEquals("resets 18:30", UsageModel.resetsShort(now, "2026-12-01T18:30:00Z", utc, Locale.US))
        assertEquals("resets Fri", UsageModel.resetsShort(now, "2026-12-04T09:00:00Z", utc, Locale.US))
        assertEquals("resets Dec 9", UsageModel.resetsShort(now, "2026-12-09T09:00:00Z", utc, Locale.US))
        assertEquals("resets soon", UsageModel.resetsShort(now, "2026-12-01T11:00:00Z", utc, Locale.US))
        assertNull(UsageModel.resetsShort(now, null, utc, Locale.US))
    }
}
