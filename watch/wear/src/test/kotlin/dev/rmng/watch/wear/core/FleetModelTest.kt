package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FleetModelTest {
    private val summary = Fixtures.summary()

    @Test fun rowsPutAttentionFirstThenWorking() {
        val ids = FleetModel.rows(summary).map { it.id }
        assertEquals(
            listOf("pega-we-150", "pega-we-131", "pega-we-142", "pega-we-142b", "haoran-dev-1642", "pega-we-120", "pega-we-121"),
            ids,
        )
        assertEquals(summary.clones.size, ids.toSet().size)
    }

    @Test fun rowsFollowTheAttentionOrderEvenWhenTheServerListDiffers() {
        val shuffled = summary.copy(clones = summary.clones.reversed(), attention = listOf("pega-we-131", "pega-we-150", "gone-clone"))
        val ids = FleetModel.rows(shuffled).map { it.id }
        assertEquals(listOf("pega-we-131", "pega-we-150"), ids.take(2))
        assertEquals(setOf("pega-we-142b", "pega-we-142"), ids.subList(2, 4).toSet())
    }

    @Test fun dotAttentionWinsOverState() {
        fun dot(id: String) = FleetModel.dot(summary.clone(id)!!, id in summary.attention)
        assertEquals(Dot.UNREAD, dot("pega-we-131"))
        assertEquals(Dot.WORKING, dot("pega-we-142"))
        assertEquals(Dot.IDLE, dot("pega-we-120"))
        assertEquals(Dot.UNKNOWN, dot("haoran-dev-1642"))
    }

    @Test fun anUnreadCloneOutsideTheAttentionListShowsItsState() {
        // A muted or sub clone the server leaves out of `attention` is not rose, so the rose
        // rows are exactly the ones the "need you" count counts.
        val unreadSub = summary.clone("pega-we-142b")!!.copy(unread = true)
        assertEquals(Dot.WORKING, FleetModel.dot(unreadSub, attention = false))
        assertEquals(Dot.OFFLINE, FleetModel.dot(summary.clone("pega-we-131")!!, attention = false))
    }

    @Test fun sessionDot() {
        val s = AgentSession(id = "x")
        assertEquals(SessionDot.BUSY, FleetModel.sessionDot(s.copy(status = SessionStatus.BUSY)))
        assertEquals(SessionDot.WAITING, FleetModel.sessionDot(s.copy(status = SessionStatus.WAITING)))
        assertEquals(SessionDot.IDLE, FleetModel.sessionDot(s.copy(status = SessionStatus.IDLE)))
        assertEquals(SessionDot.OTHER, FleetModel.sessionDot(s.copy(status = SessionStatus.SHELL)))
    }

    @Test fun glanceFromTheFixture() {
        val g = GlanceModel.of(summary)
        assertTrue(g.hasData)
        assertEquals(2, g.attention)
        assertEquals(2, g.working)
        // idle counts idle and unknown: pega-we-150, pega-we-120, haoran-dev-1642, pega-we-121.
        assertEquals(4, g.idle)
        // pega-we-142b is a sub clone.
        assertEquals(6, g.total)
        assertEquals(listOf("Add retry to the invo…", "pega-we-131"), g.titles)
        assertTrue(g.titles.all { it.length <= GlanceModel.TITLE_CHARS })
        // The full title, and pega-we-150's one waiting session.
        assertEquals(AttentionLead("pega-we-150", "Add retry to the invoice webhook", oneWaiting = true), g.lead)
    }

    @Test fun theLeadIsTheFirstAttentionCloneTheListHas() {
        assertEquals("pega-we-131", GlanceModel.of(summary.copy(attention = listOf("gone", "pega-we-131"))).lead?.id)
        // pega-we-131 has no session counts.
        assertEquals(false, GlanceModel.of(summary.copy(attention = listOf("pega-we-131"))).lead?.oneWaiting)
        assertNull(GlanceModel.of(summary.copy(attention = emptyList())).lead)
        assertNull(GlanceModel.EMPTY.lead)
    }

    @Test fun glanceOfNothing() {
        assertFalse(GlanceModel.of(null).hasData)
        assertEquals(GlanceModel.EMPTY, GlanceModel.of(null))
    }

    @Test fun glanceEqualityDecidesSurfaceUpdates() {
        val a = GlanceModel.of(summary)
        // A change the tile does not show (an account bar) keeps the model equal.
        assertEquals(a, GlanceModel.of(summary.copy(accounts = emptyList())))
        // A new title changes the tile but not the complication.
        val renamed = summary.copy(clones = summary.clones.map { if (it.id == "pega-we-131") it.copy(title = "Renamed") else it })
        val b = GlanceModel.of(renamed)
        assertNotEquals(a, b)
        assertEquals(a.complicationKey, b.complicationKey)
        // One fewer attention clone changes both.
        val c = GlanceModel.of(summary.copy(attention = listOf("pega-we-150")))
        assertNotEquals(a.complicationKey, c.complicationKey)
    }
}

class FleetGroupsTest {
    @Test fun everyCloneCountsOnce() {
        val summary = Fixtures.summary()
        val g = FleetModel.groups(summary)
        // pega-we-150 (idle) and pega-we-131 (offline) count only as attention.
        assertEquals(FleetGroups(attention = 2, working = 2, idle = 3, offline = 0), g)
        assertEquals(summary.clones.size, g.total)
        assertEquals(g, GlanceModel.of(summary).groups)
    }
}
