package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SessionFlowTest {
    private fun s(id: String, title: String = "Session $id") = AgentSession(id, Agent.CLAUDE, title = title, status = SessionStatus.IDLE)

    private val a = s("a")
    private val b = s("b")
    private val c = s("c")
    private val list = listOf(a, b, c)

    @Test fun theMiddleHasBothNeighbors() {
        assertEquals(Neighbors(a, c), SessionFlow.neighbors(list, "b"))
    }

    @Test fun theEndsDoNotWrapAround() {
        assertEquals(Neighbors(null, b), SessionFlow.neighbors(list, "a"))
        assertEquals(Neighbors(b, null), SessionFlow.neighbors(list, "c"))
        assertEquals(Neighbors.NONE, SessionFlow.neighbors(listOf(a), "a"))
    }

    /** Two processes on one id: the list shows the first, and the deck moves through the same order. */
    @Test fun aSharedIdKeepsTheFirst() {
        val second = s("b", title = "Second process")
        val order = SessionFlow.order(listOf(a, b, second, c))!!
        assertEquals(listOf(a, b, c), order)
        assertSame(b, order[1])
        assertEquals(Neighbors(b, null), SessionFlow.neighbors(order, "c"))
        assertEquals(Neighbors(a, c), SessionFlow.neighbors(order, "b"))
    }

    @Test fun aSessionNotInTheListHasNoNeighbors() {
        assertEquals(Neighbors.NONE, SessionFlow.neighbors(list, "gone"))
        assertEquals(Neighbors.NONE, SessionFlow.neighbors(emptyList(), "a"))
    }

    /** A list that never loaded (a session restored after the process died). */
    @Test fun noListHasNoNeighbors() {
        assertNull(SessionFlow.order(null))
        assertEquals(Neighbors.NONE, SessionFlow.neighbors(SessionFlow.order(null), "a"))
    }

    /** The head is item 0, then the error line when it shows, then the cards. */
    @Test fun theCardIndexCountsTheHeadAndTheErrorLine() {
        assertEquals(1, SessionFlow.sessionItemIndex(list, null, "a"))
        assertEquals(3, SessionFlow.sessionItemIndex(list, null, "c"))
        assertEquals(2, SessionFlow.sessionItemIndex(list, "HTTP 502", "a"))
        assertEquals(4, SessionFlow.sessionItemIndex(list, "HTTP 502", "c"))
        // A shared id counts once, as the list shows it.
        assertEquals(3, SessionFlow.sessionItemIndex(listOf(a, b, s("b"), c), null, "c"))
    }

    @Test fun aSessionWithoutACardHasNoIndex() {
        assertNull(SessionFlow.sessionItemIndex(list, null, "gone"))
        assertNull(SessionFlow.sessionItemIndex(null, "HTTP 502", "a"))
        assertNull(SessionFlow.sessionItemIndex(emptyList(), null, "a"))
    }

    /** With two sessions the peek names the other one's state, as its card does. */
    @Test fun thePeekOfTwoSessionsGivesTheState() {
        val now = 1_764_400_000_000L
        val busy = s("x").copy(status = SessionStatus.BUSY, since = now - 4 * 60_000)
        val waiting = s("y").copy(status = SessionStatus.WAITING, since = now - 60_000, waitingFor = "input needed")
        val pair = listOf(busy, waiting)
        assertEquals("Next · Busy · 4 min", SessionFlow.peekLabel(pair, busy, toNext = true, now))
        assertEquals("Previous · Waiting", SessionFlow.peekLabel(pair, waiting, toNext = false, now))
        // A state that just changed reads without a time.
        assertEquals("Next · Busy", SessionFlow.peekLabel(pair, busy.copy(since = now - 2_000), toNext = true, now))
        // A card too narrow for the time.
        assertEquals("Next · Busy", SessionFlow.peekLabel(pair, busy, toNext = true, now, short = true))
    }

    /** With more than two, the peek gives the place: the dot already shows the state. */
    @Test fun thePeekOfMoreSessionsGivesThePlace() {
        assertEquals("Next · 3 of 3", SessionFlow.peekLabel(list, c, toNext = true, 0L))
        assertEquals("Previous · 1 of 3", SessionFlow.peekLabel(list, a, toNext = false, 0L))
        assertEquals("Previous", SessionFlow.peekLabel(list, a, toNext = false, 0L, short = true))
    }
}
