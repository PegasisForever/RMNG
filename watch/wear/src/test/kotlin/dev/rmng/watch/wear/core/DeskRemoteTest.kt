package dev.rmng.watch.wear.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The desk remote's crown steps ([RemoteDial]) and its one switch at a time ([DeskSwitch]). */
class DeskRemoteTest {
    private val step = 100f

    private fun dial() = RemoteDial(step, gapMs = 200)

    @Test fun eachStepOfTurnMovesOneCloneWithATick() {
        val d = dial()
        assertEquals(RemoteDial.Turn(0, null), d.onCrown(0, 5, 60f, 0))
        assertEquals(RemoteDial.Turn(1, Detent.Step), d.onCrown(0, 5, 60f, 16))
        // The 20 px left over count toward the next step.
        assertEquals(RemoteDial.Turn(1, null), d.onCrown(1, 5, 70f, 32))
        assertEquals(RemoteDial.Turn(2, Detent.Step), d.onCrown(1, 5, 10f, 48))
        assertEquals(RemoteDial.Turn(1, Detent.Step), d.onCrown(2, 5, -100f, 64))
    }

    @Test fun aTurnBackDropsWhatTheOtherWayGathered() {
        val d = dial()
        d.onCrown(2, 5, 90f, 0)
        assertEquals(RemoteDial.Turn(2, null), d.onCrown(2, 5, -90f, 16))
        assertEquals(RemoteDial.Turn(1, Detent.Step), d.onCrown(2, 5, -10f, 32))
    }

    @Test fun aNewGestureStartsAFullStepAway() {
        val d = dial()
        d.onCrown(0, 5, 90f, 0)
        // 300 ms later: a new gesture, the 90 px are gone.
        assertEquals(RemoteDial.Turn(0, null), d.onCrown(0, 5, 20f, 300))
    }

    @Test fun aFastEventMovesSeveralClonesAndStopsAtTheEnd() {
        val d = dial()
        assertEquals(RemoteDial.Turn(3, Detent.Step), d.onCrown(0, 5, 320f, 0))
        assertEquals(RemoteDial.Turn(4, Detent.Step), d.onCrown(3, 5, 500f, 16))
        // At the end the next push bumps, once per gesture.
        assertEquals(RemoteDial.Turn(4, Detent.Limit(atStart = false)), d.onCrown(4, 5, 50f, 32))
        assertEquals(RemoteDial.Turn(4, null), d.onCrown(4, 5, 200f, 48))
        // A new gesture bumps again.
        assertEquals(RemoteDial.Turn(4, Detent.Limit(atStart = false)), d.onCrown(4, 5, 50f, 400))
    }

    @Test fun theFirstCloneBumpsATurnBack() {
        val d = dial()
        assertEquals(RemoteDial.Turn(0, Detent.Limit(atStart = true)), d.onCrown(0, 5, -10f, 0))
        // Turning on toward the end leaves the limit and steps.
        assertEquals(RemoteDial.Turn(1, Detent.Step), d.onCrown(0, 5, 100f, 16))
    }

    @Test fun oneCloneOrNoneOnlyBumps() {
        val d = dial()
        assertEquals(RemoteDial.Turn(0, Detent.Limit(atStart = false)), d.onCrown(0, 1, 500f, 0))
        assertEquals(RemoteDial.Turn(0, null), d.onCrown(0, 0, 500f, 400))
    }

    // --- DeskSwitch ---

    @Test fun aRestedAimSwitchesOnce() {
        val s = DeskSwitch(desk = "a", target = null)
        s.show("a")
        s.aim("b")
        assertNull("not before the crown rests", s.due())
        s.rest()
        assertEquals("b", s.due())
        assertEquals("b", s.inFlight)
        assertNull("one switch at a time", s.due())
        assertEquals(DeskSwitch.Outcome.SHOWN, s.done("b", null))
        assertEquals("b", s.desk)
        assertNull(s.inFlight)
        assertNull("nothing more to send", s.due())
    }

    @Test fun aQuickTurnThroughTheListSendsOnlyWhereItRests() {
        val s = DeskSwitch(desk = "a", target = "a")
        s.aim("b")
        s.aim("c")
        s.aim("d")
        s.rest()
        assertEquals("d", s.due())
    }

    @Test fun theLatestRestedTargetWinsAfterTheSwitchInFlight() {
        val s = DeskSwitch(desk = "a", target = "a")
        s.aim("b")
        s.rest()
        assertEquals("b", s.due())
        s.aim("c")
        s.aim("d")
        s.rest()
        assertNull("b is still in flight", s.due())
        // b lands after the remote moved on: no confirm for it, and d goes next.
        assertEquals(DeskSwitch.Outcome.STALE, s.done("b", null))
        assertEquals("b", s.desk)
        assertEquals("d", s.due())
        assertEquals(DeskSwitch.Outcome.SHOWN, s.done("d", null))
    }

    @Test fun aTargetThatIsNotRestedWaitsForTheRest() {
        val s = DeskSwitch(desk = "a", target = "a")
        s.aim("b")
        s.rest()
        assertEquals("b", s.due())
        s.aim("c")
        s.done("b", null)
        assertNull("c has not rested", s.due())
        s.rest()
        assertEquals("c", s.due())
    }

    @Test fun turningBackToTheDeskOrToTheSwitchInFlightSendsNothing() {
        val s = DeskSwitch(desk = "a", target = "a")
        s.aim("b")
        s.aim("a")
        s.rest()
        assertNull("the desk shows a", s.due())
        s.aim("b")
        s.rest()
        assertEquals("b", s.due())
        s.aim("c")
        s.aim("b")
        s.rest()
        assertNull("b is already on its way", s.due())
        assertEquals(DeskSwitch.Outcome.SHOWN, s.done("b", null))
        assertNull(s.due())
    }

    @Test fun turningBackToTheDeskWhileASwitchIsInFlightSwitchesBackOnceItLands() {
        val s = DeskSwitch(desk = "a", target = "a")
        s.aim("b")
        s.rest()
        assertEquals("b", s.due())
        s.aim("a")
        s.rest()
        assertNull("b is in flight", s.due())
        assertEquals(DeskSwitch.Outcome.STALE, s.done("b", null))
        assertEquals("the desk now shows b, and the crown rested on a", "a", s.due())
        assertEquals(DeskSwitch.Outcome.SHOWN, s.done("a", null))
        assertNull(s.due())
    }

    @Test fun aShownCloneIsNotSwitchedToWhenASwitchLands() {
        val s = DeskSwitch(desk = "a", target = "a")
        s.aim("b")
        s.rest()
        assertEquals("b", s.due())
        s.aim("c")
        s.show("a")
        s.rest()
        assertEquals(DeskSwitch.Outcome.STALE, s.done("b", null))
        assertNull("a was shown, not aimed", s.due())
    }

    @Test fun aFailureShowsAndDoesNotRetryOnItsOwn() {
        val s = DeskSwitch(desk = "a", target = "a")
        s.aim("b")
        s.rest()
        s.due()
        assertEquals(DeskSwitch.Outcome.FAILED, s.done("b", "HTTP 502"))
        assertEquals("HTTP 502", s.failure)
        assertEquals("a", s.desk)
        assertNull(s.due())
        // Turning away and back aims again, and clears the failure.
        s.aim("c")
        assertNull(s.failure)
        s.aim("b")
        s.rest()
        assertEquals("b", s.due())
    }

    @Test fun aFailureForAClonePassedByIsQuiet() {
        val s = DeskSwitch(desk = "a", target = "a")
        s.aim("b")
        s.rest()
        s.due()
        s.aim("c")
        assertEquals(DeskSwitch.Outcome.STALE, s.done("b", "HTTP 502"))
        assertNull(s.failure)
    }

    @Test fun theSummarySaysWhatTheDeskShows() {
        val s = DeskSwitch(desk = "a", target = "a")
        s.aim("b")
        // Another desk picked b before the crown rested: nothing to send.
        s.deskIs("b")
        s.rest()
        assertNull(s.due())
        // Another desk moves on: the remote stays on b and does not fight it.
        s.deskIs("c")
        s.rest()
        assertNull(s.due())
        assertEquals("c", s.desk)
    }

    @Test fun showAsksForNoSwitch() {
        val s = DeskSwitch(desk = "a", target = "a")
        s.show("b")
        s.rest()
        assertNull(s.due())
        assertEquals("b", s.target)
    }
}
