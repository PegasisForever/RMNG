package dev.rmng.watch.phone.widget

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.rmng.watch.phone.FleetSnapshot
import dev.rmng.watch.phone.RingKind
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the widget says, and which layout and ring size it picks. */
class WidgetModelTest {
    private val zone = ZoneId.of("Europe/Berlin")

    private fun at(text: String): Long = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun theStampIsTheTimeOnTheSameDay() {
        val now = at("2026-11-30T18:05:00")
        assertEquals("14:32", WidgetClock.stamp(at("2026-11-30T14:32:10"), now, zone, Locale.US, h24 = true))
        assertEquals("2:32 PM", WidgetClock.stamp(at("2026-11-30T14:32:10"), now, zone, Locale.US, h24 = false))
        assertEquals("0:05", WidgetClock.stamp(at("2026-11-30T00:05:00"), now, zone, Locale.US, h24 = true))
    }

    @Test
    fun theStampNamesTheDayWithinAWeekAndTheDateBeyond() {
        val now = at("2026-11-30T08:00:00")
        assertEquals("Sun 23:58", WidgetClock.stamp(at("2026-11-29T23:58:00"), now, zone, Locale.US, h24 = true))
        assertEquals("Tue 9:15 AM", WidgetClock.stamp(at("2026-11-24T09:15:00"), now, zone, Locale.US, h24 = false))
        assertEquals("Nov 23", WidgetClock.stamp(at("2026-11-23T09:15:00"), now, zone, Locale.US, h24 = true))
    }

    @Test
    fun aStampFromTheFutureIsTheTime() {
        // The phone's clock was set back after the save.
        assertEquals("10:00", WidgetClock.stamp(at("2026-12-01T10:00:00"), at("2026-11-30T09:00:00"), zone, Locale.US, h24 = true))
    }

    @Test
    fun theModelCarriesTheRingTheCountsAndTheTime() {
        val fleet = FleetSnapshot.of(Sample.summary, savedAt = 42L)
        val model = WidgetModel.of(fleet, configured = true) { "14:32" }
        assertEquals(
            listOf(RingKind.ATTENTION, RingKind.ATTENTION, RingKind.WORKING, RingKind.WORKING, RingKind.WORKING, RingKind.WORKING, RingKind.IDLE, RingKind.IDLE, RingKind.UNKNOWN, RingKind.OFFLINE),
            model.ring,
        )
        assertEquals(2, model.counts?.attention)
        assertEquals("as of 14:32", model.asOf)
        assertEquals("RMNG fleet: 2 need you, 4 working, 3 idle, 1 offline, as of 14:32", model.description)
    }

    @Test
    fun withNoSummaryTheModelSaysWhy() {
        val unset = WidgetModel.of(null, configured = false) { "x" }
        assertTrue(unset.ring.isEmpty())
        assertNull(unset.counts)
        assertNull(unset.asOf)
        assertEquals("not set up", unset.empty)
        assertEquals("RMNG fleet: not set up", unset.description)
        assertEquals("no summary", WidgetModel.of(null, configured = true) { "x" }.empty)
        assertNull("no save time", WidgetModel.of(FleetSnapshot.of(Sample.summary, null), true) { "x" }.asOf)
    }

    @Test
    fun theLayoutFollowsTheSize() {
        assertEquals(WidgetLayout.SMALL, WidgetLayout.of(DpSize(130.dp, 130.dp)))
        assertEquals(WidgetLayout.SMALL, WidgetLayout.of(DpSize(150.dp, 180.dp)))
        assertEquals(WidgetLayout.WIDE, WidgetLayout.of(DpSize(260.dp, 120.dp)))
        assertEquals(WidgetLayout.WIDE, WidgetLayout.of(DpSize(350.dp, 230.dp)))
        assertEquals(WidgetLayout.LARGE, WidgetLayout.of(DpSize(200.dp, 220.dp)))
        assertEquals(WidgetLayout.LARGE, WidgetLayout.of(DpSize(300.dp, 230.dp)))
        assertEquals(WidgetLayout.SMALL, WidgetLayout.of(DpSize(190.dp, 120.dp)))
    }

    private val widths = TextWidths(time = 60f, line = 160f, row = 70f, rows = 3)

    @Test
    fun theRingFillsTheSpaceItsLayoutLeaves() {
        val small = WidgetGeometry.of(DpSize(130.dp, 130.dp), widths)
        assertEquals(WidgetLayout.SMALL, small.layout)
        assertEquals("the time line takes 4 + 11 x 1.34", 130f - 18.74f - 24f, small.ring, 0.01f)
        assertEquals(1f, small.text, 0f)
        assertEquals("no time line", 130f - 24f, WidgetGeometry.of(DpSize(130.dp, 130.dp), widths.copy(time = 0f)).ring, 0.01f)
        val wide = WidgetGeometry.of(DpSize(260.dp, 120.dp), widths)
        assertEquals(WidgetLayout.WIDE, wide.layout)
        assertEquals(96f, wide.ring, 0.01f)
        assertEquals(1f, wide.text, 0f)
        val large = WidgetGeometry.of(DpSize(200.dp, 220.dp), widths)
        assertEquals(WidgetLayout.LARGE, large.layout)
        assertEquals("the counts line and the time line take 12 + 13 x 1.34 + 11 x 1.34", 220f - 24f - 12f - 32.16f, large.ring, 0.01f)
        assertEquals("capped", 200f, WidgetGeometry.of(DpSize(400.dp, 600.dp), widths).ring, 0.01f)
        assertEquals("an unknown size is the 2 by 2 default", 110f - 18.74f - 24f, WidgetGeometry.of(DpSize.Zero, widths).ring, 0.01f)
        assertEquals("no smaller than the minimum", 48f, WidgetGeometry.of(DpSize(40.dp, 40.dp), widths).ring, 0.01f)
    }

    @Test
    fun aLargeFontShrinksTheOutsideTextToFit() {
        val wide = WidgetGeometry.of(DpSize(260.dp, 120.dp), widths, fontScale = 2f)
        // Three rows and the time at twice the size are 134 dp tall, with 90 dp of room.
        assertEquals(90f / (2f * 1.34f * (3 * 13f + 11f)), wide.text, 0.001f)
        assertEquals("the ring keeps its size", 96f, wide.ring, 0.01f)
        val large = WidgetGeometry.of(DpSize(200.dp, 220.dp), widths, fontScale = 1.5f)
        // The counts line is 240 dp wide at 1.5, with 176 dp of room.
        assertEquals(176f / 240f, large.text, 0.001f)
        assertEquals(220f - 24f - 12f - 32.16f * 1.5f * (176f / 240f), large.ring, 0.01f)
        val small = WidgetGeometry.of(DpSize(130.dp, 130.dp), widths, fontScale = 1.5f)
        assertEquals("the time line fits", 1f, small.text, 0f)
        assertEquals(130f - 4f - 11f * 1.34f * 1.5f - 24f, small.ring, 0.01f)
        assertEquals("never below half", 0.5f, WidgetGeometry.of(DpSize(130.dp, 130.dp), widths.copy(time = 400f)).text, 0f)
    }

    @Test
    fun thePartsAreTheCountsOutsideTheRing() {
        val model = WidgetModel.of(FleetSnapshot.of(Sample.summary, 1L), true) { "x" }
        assertEquals(listOf("4 working", "3 idle", "1 offline"), model.parts.map { it.text })
        val noneOffline = model.copy(counts = model.counts?.copy(offline = 0))
        assertEquals(listOf("4 working", "3 idle"), noneOffline.parts.map { it.text })
        assertTrue(WidgetModel.of(null, true) { "x" }.parts.isEmpty())
    }

    @Test
    fun theTextInsideTheRingScalesWithIt() {
        val g = WidgetGeometry(WidgetLayout.SMALL, ring = 100f)
        assertEquals(7f, g.stroke, 0.01f)
        assertEquals(34f, g.number, 0.01f)
        assertEquals(11f, g.label, 0.01f)
        assertEquals("the label keeps a readable size", 9f, WidgetGeometry(WidgetLayout.SMALL, 48f).label, 0.01f)
    }
}
