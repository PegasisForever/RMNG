package dev.rmng.watch.wear.core

import dev.rmng.watch.wear.core.CrownPull.Ends
import dev.rmng.watch.wear.core.CrownPull.Side
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.exp

/** The crown's pull past a transcript's end, driven by crown event times only. */
class CrownPullTest {
    private val commit = 128f
    private val pull = CrownPull(commit)

    private val atEnd = Ends(atEnd = true, atTop = false, hasNext = true, hasPrevious = true)
    private val atTop = Ends(atEnd = false, atTop = true, hasNext = true, hasPrevious = true)
    private val between = Ends(atEnd = false, atTop = false, hasNext = true, hasPrevious = true)

    private var t = 10_000L
    private val commits = mutableListOf<CrownPull.Taken>()

    /**
     * [events] crown events of [px], one per 16 ms frame, each followed by [leftover] px the list
     * could not take (positive past the end). Returns what the pull took of each leftover.
     */
    private fun turn(events: Int, px: Float, leftover: Float, ends: Ends = atEnd): List<Float> = (0 until events).map {
        t += FRAME_MS
        pull.onCrown(t, px, ends)
        val taken = pull.onPostScroll(leftover, ends)
        if (taken.commit != null) commits += taken
        taken.px
    }

    /** A stop longer than a gesture's gap. */
    private fun pause() {
        t += CrownPull.GESTURE_GAP_MS + 100
    }

    private fun unarmed(px: Float) = CrownPull.UNARMED_CAP * (1f - exp(-px / commit))

    /** A fast turn from the middle runs into the end: the peek shows the way, a third at most, and nothing switches. */
    @Test fun anUnarmedGestureShowsTheWayAndNeverSwitches() {
        t += FRAME_MS
        assertNull(pull.onCrown(t, 30f, between))
        // The list scrolls for these: nothing is left over.
        assertEquals(0f, pull.onPostScroll(0f, between).px)
        val taken = turn(40, 30f, 30f)
        assertEquals("the pull takes every leftover", List(40) { 30f }, taken)
        assertEquals(unarmed(1200f), pull.progress, 1e-4f)
        assertTrue(pull.progress <= CrownPull.UNARMED_CAP)
        assertTrue(commits.isEmpty())
    }

    /** A stop at the end, then a turn: it switches once, as the pull reaches 64 dp, and takes the rest of the turn. */
    @Test fun aStopAtTheEndThenATurnSwitchesOnce() {
        turn(3, 20f, 0f, between)
        pause()
        t += FRAME_MS
        assertEquals(Side.NEXT, pull.onCrown(t, 20f, atEnd))
        assertEquals(20f, pull.onPostScroll(20f, atEnd).px)
        assertEquals(20f / commit, pull.progress, 1e-4f)
        // 120 px: short of the commit by 8.
        turn(5, 20f, 20f)
        assertTrue(commits.isEmpty())
        assertEquals(120f / commit, pull.progress, 1e-4f)
        turn(1, 20f, 20f)
        assertEquals(1, commits.size)
        assertEquals(Side.NEXT, commits.single().commit)
        assertEquals(0f, pull.progress)

        // The rest of the gesture: taken, no second switch, and the deck holds the crown, also
        // after the events it took while the switch ran.
        assertTrue(pull.holds(t + FRAME_MS))
        t += FRAME_MS
        pull.held(t)
        assertTrue(pull.holds(t + FRAME_MS))
        assertEquals(List(20) { 20f }, turn(20, 20f, 20f))
        assertEquals(1, commits.size)
        assertEquals(0f, pull.progress)
        assertFalse(pull.holds(t + CrownPull.GESTURE_GAP_MS + 1))
    }

    /** At the top, a turn up switches to the previous session the same way. */
    @Test fun aStopAtTheTopThenATurnUpSwitchesBack() {
        pause()
        t += FRAME_MS
        assertEquals(Side.PREVIOUS, pull.onCrown(t, -20f, atTop))
        pull.onPostScroll(-20f, atTop)
        assertEquals(-20f / commit, pull.progress, 1e-4f)
        turn(6, -20f, -20f, atTop)
        assertEquals(Side.PREVIOUS, commits.single().commit)
    }

    /** A turn up that starts at the end does not arm it: the stop must be followed by a turn further. */
    @Test fun aTurnAwayFromTheEndArmsNothing() {
        pause()
        t += FRAME_MS
        assertNull(pull.onCrown(t, -20f, atEnd))
        assertNull(pull.armed)
    }

    /** A turn back drains the pull before the list moves. */
    @Test fun aTurnBackDrainsThePullFirst() {
        pause()
        turn(5, 20f, 20f)
        assertEquals(100f, pull.pull)
        assertEquals(-30f, pull.onPreScroll(-30f))
        assertEquals(70f, pull.pull)
        // Only what is left of the pull: the list takes the rest.
        assertEquals(-70f, pull.onPreScroll(-100f))
        assertEquals(0f, pull.pull)
        assertEquals(0f, pull.onPreScroll(-10f))
        // A turn the pull's own way passes to the list.
        turn(1, 20f, 20f)
        assertEquals(0f, pull.onPreScroll(10f))

        pull.drop()
        pause()
        turn(2, -20f, -20f, atTop)
        assertEquals(15f, pull.onPreScroll(15f))
        assertEquals(-25f, pull.pull)
    }

    /** A finger down disarms: touch drags keep the list's stretch, and the rest of the crown gesture only shows the way. */
    @Test fun aTouchDisarmsUntilTheNextGesture() {
        pause()
        turn(3, 20f, 20f)
        pull.onTouch()
        assertDisarmedAtZero()
        // A touch drag past the end: the list keeps it.
        assertEquals(0f, pull.onPostScroll(40f, atEnd).px)
        assertEquals(0f, pull.pull)
        // The crown again, inside the same gesture: unarmed.
        turn(20, 20f, 20f)
        assertTrue(commits.isEmpty())
        assertEquals(unarmed(400f), pull.progress, 1e-4f)
        // The next gesture arms again.
        pause()
        turn(8, 20f, 20f)
        assertEquals(1, commits.size)
    }

    /** A record that moves the end drops the pull, and the turn that goes on cannot switch. */
    @Test fun theEndMovingDisarms() {
        pause()
        turn(3, 20f, 20f)
        pull.drop()
        assertDisarmedAtZero()
        turn(20, 20f, 20f)
        assertTrue(commits.isEmpty())
    }

    /** With no session that way, the pull takes nothing: the list keeps its stretch and its limit bump. */
    @Test fun noNeighborTakesNothing() {
        val last = atEnd.copy(hasNext = false)
        pause()
        t += FRAME_MS
        assertNull(pull.onCrown(t, 20f, last))
        assertEquals(List(10) { 0f }, turn(10, 20f, 20f, last))
        assertDisarmedAtZero()
        assertTrue(commits.isEmpty())
    }

    /** While the transcript loads (or anything else blocks a switch), the gesture arms nothing and the pull takes nothing. */
    @Test fun aBlockedScreenTakesNothing() {
        val loading = atEnd.copy(blocked = true)
        pause()
        t += FRAME_MS
        assertNull(pull.onCrown(t, 20f, loading))
        assertEquals(List(10) { 0f }, turn(10, 20f, 20f, loading))
        assertDisarmedAtZero()

        // Blocked mid-pull: the pull drops.
        pause()
        turn(3, 20f, 20f)
        assertEquals(60f, pull.pull)
        assertEquals(0f, pull.onPostScroll(20f, loading).px)
        assertDisarmedAtZero()
    }

    /** The switch's speed: the pull's px per second over the last 50 ms of crown events. */
    @Test fun theCommitVelocityIsTheRateOfTheLast50Ms() {
        pause()
        turn(7, 20f, 20f)
        // 20 px per 16 ms frame.
        assertEquals(1_250f, commits.single().velocity, 1f)

        pull.drop()
        pause()
        // Slow, then brisk: only the brisk end counts.
        turn(4, 5f, 5f)
        turn(2, 40f, 40f)
        assertEquals(1, commits.size)
        turn(1, 40f, 40f)
        assertEquals(2, commits.size)
        // From the event 64 ms back: 5 + 3 x 40 px over 64 ms.
        assertEquals(125f * 1000f / 64f, commits.last().velocity, 1f)
    }

    /**
     * A gesture that starts while the deck switches never arms. The deck holds it only while the
     * switch runs: once it ends, the rest of the gesture turns the new list and pulls only to
     * show the way.
     */
    @Test fun aGestureThatStartsDuringASwitchTurnsTheListOnceItEnds() {
        pause()
        t += FRAME_MS
        pull.held(t)
        t += FRAME_MS
        pull.held(t)
        assertNull(pull.armed)
        assertFalse(pull.spent)
        // The switch ended mid-gesture: the deck lets the rest of it go.
        assertFalse(pull.holds(t + FRAME_MS))
        assertEquals(List(10) { 20f }, turn(10, 20f, 20f))
        assertTrue(commits.isEmpty())
        assertEquals(unarmed(200f), pull.progress, 1e-4f)
    }

    /** A pull springing back goes on from what it shows when the crown pulls again. */
    @Test fun aNewLeftoverCarriesOnFromTheShownPull() {
        pause()
        turn(4, 20f, 20f)
        pull.release()
        assertEquals(0f, pull.pull)
        assertEquals(Side.NEXT, pull.armed)
        pull.carry(0.5f)
        assertEquals(64f, pull.pull, 1e-3f)

        pull.drop()
        pull.carry(0.2f)
        assertEquals(0.2f, pull.progress, 1e-4f)
    }

    private fun assertDisarmedAtZero() {
        assertNull(pull.armed)
        assertEquals(0f, pull.pull)
        assertEquals(0f, pull.progress)
    }

    private companion object {
        const val FRAME_MS = 16L
    }
}
