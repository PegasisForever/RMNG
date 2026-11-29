package dev.rmng.watch.phone

import org.junit.Assert.assertEquals
import org.junit.Test

class BackoffTest {
    @Test
    fun doublesUpToTheMax() {
        val b = Backoff(initialMs = 1_000, maxMs = 30_000)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), List(7) { b.next() })
    }

    @Test
    fun aStableConnectionStartsOver() {
        val b = Backoff(initialMs = 1_000, maxMs = 30_000, stableMs = 30_000)
        repeat(4) { b.next() }
        assertEquals(1_000L, b.next(upMs = 30_000))
        assertEquals(2_000L, b.next())
    }

    @Test
    fun aShortConnectionKeepsBackingOff() {
        val b = Backoff(initialMs = 1_000, maxMs = 30_000, stableMs = 30_000)
        b.next()
        b.next()
        // The server took the stream and dropped it after 2 s: not healthy.
        assertEquals(4_000L, b.next(upMs = 2_000))
        assertEquals(3, b.failures)
    }

    @Test
    fun manyFailuresNeverOverflow() {
        val b = Backoff(initialMs = 1_000, maxMs = 30_000)
        repeat(200) { b.next() }
        assertEquals(30_000L, b.next())
    }
}
