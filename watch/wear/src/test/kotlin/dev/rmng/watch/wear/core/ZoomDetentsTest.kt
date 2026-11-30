package dev.rmng.watch.wear.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The crown's ticks and bumps on the screenshot zoom. */
class ZoomDetentsTest {
    private val detents = ZoomDetents(gapMs = 200)
    private var t = 1_000L

    /** One crown event 16 ms after the last, from [from] to [to], the crown asking for [raw]. */
    private fun crown(from: Float, to: Float, raw: Float = to): Detent? {
        t += 16
        return detents.onCrown(from, to, raw, t)
    }

    @Test fun stepsAreHalfDoublings() {
        assertEquals(listOf(0, 0, 1, 1, 2, 3, 4, 5, 5), listOf(1f, 1.4f, 1.42f, 1.99f, 2f, 2.83f, 4f, 5.66f, 6f).map(ZoomDetents::step))
        // Outside the limits a step is the limit's.
        assertEquals(0, ZoomDetents.step(0.7f))
        assertEquals(5, ZoomDetents.step(7.8f))
    }

    /** One tick per step crossed, either way, and none within a step. */
    @Test fun aTickAtEachStep() {
        assertNull(crown(1f, 1.3f))
        assertEquals(Detent.Step, crown(1.3f, 1.5f))
        assertNull(crown(1.5f, 1.9f))
        assertEquals(Detent.Step, crown(1.9f, 2.1f))
        assertEquals(Detent.Step, crown(2.1f, 1.9f))
        // A fast turn across two steps ticks once.
        assertEquals(Detent.Step, crown(1.9f, 3f))
    }

    /** Pushing past a limit bumps once per gesture, and again after a pause. */
    @Test fun oneBumpPerGestureAtALimit() {
        assertEquals(Detent.Limit(atStart = false), crown(5.8f, 6f, raw = 6.2f))
        assertNull(crown(6f, 6f, raw = 6.6f))
        assertNull(crown(6f, 6f, raw = 7f))
        t += 300
        assertEquals(Detent.Limit(atStart = false), crown(6f, 6f, raw = 7.2f))
    }

    @Test fun theFittedSizeBumpsAtTheStart() {
        assertEquals(Detent.Limit(atStart = true), crown(1f, 1f, raw = 0.9f))
        assertNull(crown(1f, 1f, raw = 0.8f))
    }

    /** Turning back inside the limits re-arms the bump, as a list's end does. */
    @Test fun turningBackInsideReArmsTheBump() {
        assertEquals(Detent.Limit(atStart = false), crown(6f, 6f, raw = 6.3f))
        assertNull(crown(6f, 5.8f))
        assertEquals(Detent.Limit(atStart = false), crown(5.8f, 6f, raw = 6.1f))
    }

    /** A bump wins over a step crossed by the same event. */
    @Test fun aBumpWinsOverAStep() {
        assertEquals(Detent.Limit(atStart = false), crown(5.5f, 6f, raw = 6.4f))
    }
}
