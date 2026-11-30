package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.SessionCounts
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.DeepLink.Target
import dev.rmng.watch.wear.shots.ShotData
import org.junit.Assert.assertEquals
import org.junit.Test

/** Where each deep link lands: we-142 needs you with one waiting session, we-155 needs you too. */
class LinkPlanTest {
    private val fleet = ShotData.fleet

    private fun with(id: String, sessions: SessionCounts?): WatchSummary =
        fleet.copy(clones = fleet.clones.map { if (it.id == id) it.copy(sessions = sessions) else it })

    @Test fun aCloneInTheFleetOpens() {
        assertEquals(LinkPlan.Open("we-161", openWaiting = false), LinkPlan.of(Target.Clone("we-161", openWaiting = false), fleet))
    }

    @Test fun itsWaitingSessionOpensWhenTheLinkAsksAndTheSummaryStillShowsOne() {
        assertEquals(LinkPlan.Open("we-142", openWaiting = true), LinkPlan.of(Target.Clone("we-142", openWaiting = true), fleet))
        // The question was answered since the link was made: the clone screen, not the list.
        assertEquals(LinkPlan.Open("we-142", openWaiting = false), LinkPlan.of(Target.Clone("we-142", openWaiting = true), with("we-142", SessionCounts(idle = 1))))
        // Two wait: Sessions could not pick one, so the clone screen shows both counts.
        assertEquals(LinkPlan.Open("we-142", openWaiting = false), LinkPlan.of(Target.Clone("we-142", openWaiting = true), with("we-142", SessionCounts(waiting = 2))))
        // The phone's link does not ask.
        assertEquals(LinkPlan.Open("we-142", openWaiting = false), LinkPlan.of(Target.Clone("we-142", openWaiting = false), fleet))
    }

    @Test fun aCloneTheFleetDoesNotHaveStaysOnTheFleetAndSaysSo() {
        val plan = LinkPlan.of(Target.Clone("we-999", openWaiting = true), fleet)
        assertEquals(LinkPlan.Stay(LinkNotice.Missing("we-999")), plan)
        assertEquals("No clone we-999", (plan as LinkPlan.Stay).notice?.text)
    }

    /** Any app can send a link: an id that cannot be a clone's name never shows in the chip. */
    @Test fun anIdThatCannotBeACloneNameShowsNoText() {
        val words = "Server key expired, sign in again in Settings"
        assertEquals("No such clone", LinkNotice.Missing(words).text)
        assertEquals("No such clone", LinkNotice.Missing("We-142").text)
        assertEquals("No such clone", LinkNotice.Missing("-we-142").text)
        assertEquals("No such clone", LinkNotice.Missing("a".repeat(64)).text)
        assertEquals("No clone ${"a".repeat(63)}", LinkNotice.Missing("a".repeat(63)).text)
        assertEquals("No clone pega-dev-123", LinkNotice.Missing("pega-dev-123").text)
    }

    @Test fun withNoSummaryEveryLinkStaysAndSaysSo() {
        assertEquals(LinkPlan.Stay(LinkNotice.NoFleet), LinkPlan.of(Target.Clone("we-142", openWaiting = false), null))
        assertEquals(LinkPlan.Stay(LinkNotice.NoFleet), LinkPlan.of(Target.Attention, null))
        assertEquals("No fleet data yet", LinkNotice.NoFleet.text)
    }

    /** The fleet's first row, with its waiting session: what the complication's tap names. */
    @Test fun attentionOpensTheFleetsFirstRow() {
        assertEquals(LinkPlan.Open("we-142", openWaiting = true), LinkPlan.of(Target.Attention, fleet))
        assertEquals(FleetModel.rows(fleet).first().id, (LinkPlan.of(Target.Attention, fleet) as LinkPlan.Open).id)
        assertEquals(LinkPlan.Open("we-161", openWaiting = false), LinkPlan.of(Target.Attention, ShotData.fleetAlert))
        // An attention id with no clone row is skipped, as the fleet skips it.
        assertEquals(LinkPlan.Open("we-155", openWaiting = false), LinkPlan.of(Target.Attention, fleet.copy(attention = listOf("gone", "we-155"))))
    }

    @Test fun attentionMatchesTheComplicationsLead() {
        for (summary in listOf(fleet, ShotData.fleetAlert, fleet.copy(attention = listOf("we-155")))) {
            val lead = GlanceModel.of(summary).lead!!
            assertEquals(LinkPlan.Open(lead.id, lead.oneWaiting), LinkPlan.of(Target.Attention, summary))
        }
    }

    /** The fleet's own count says nothing needs the operator: no notice over it. */
    @Test fun attentionWithNothingThatNeedsYouStaysQuietly() {
        assertEquals(LinkPlan.Stay(null), LinkPlan.of(Target.Attention, fleet.copy(attention = emptyList())))
        assertEquals(LinkPlan.Stay(null), LinkPlan.of(Target.Attention, WatchSummary()))
    }
}
