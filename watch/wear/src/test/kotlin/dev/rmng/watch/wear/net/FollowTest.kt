package dev.rmng.watch.wear.net

import dev.rmng.watch.shared.RmngHttpException
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FollowTest {
    @Test fun stopsWhenOnItemSaysSo() = runTest {
        val seen = mutableListOf<Int>()
        var opens = 0
        follow(
            open = { opens++; flowOf(1, 2, 3, 4) },
            onItem = { seen += it; it < 3 },
            onFailure = { error("no failure expected") },
        )
        assertEquals(listOf(1, 2, 3), seen)
        assertEquals(1, opens)
    }

    @Test fun reconnectsWithBackoffAndResetsAfterData() = runTest {
        val opens = mutableListOf<Long>()
        val failures = mutableListOf<Throwable?>()
        follow(
            open = {
                opens += currentTime
                when (opens.size) {
                    1, 2, 3 -> flow<Int> { throw IOException("down") }
                    4 -> flowOf(7)
                    5 -> flow { throw IOException("down again") }
                    else -> flowOf(-1)
                }
            },
            onItem = { it != -1 },
            onFailure = { failures += it; true },
        )
        // Waits: 1 s, 2 s, 4 s, then data resets the wait to 1 s, then 2 s.
        assertEquals(listOf(0L, 1_000L, 3_000L, 7_000L, 8_000L, 10_000L), opens)
        // Three failures, a clean end after the 7, one more failure.
        assertEquals(5, failures.size)
        assertEquals(null, failures[3])
        assertEquals("down again", failures[4]?.message)
    }

    @Test fun onFailureCanStop() = runTest {
        var opens = 0
        follow<Int>(
            open = { opens++; flow { throw RmngHttpException(404, "no such session", "/x") } },
            onItem = { true },
            onFailure = { (it as? RmngHttpException)?.status != 404 },
        )
        assertEquals(1, opens)
    }

    @Test fun theWaitIsCappedAt30s() = runTest {
        val opens = mutableListOf<Long>()
        val job = launch {
            follow<Int>(open = { opens += currentTime; flow { throw IOException("x") } }, onItem = { true }, onFailure = { true })
        }
        advanceTimeBy(200_000)
        job.cancel()
        val gaps = opens.zipWithNext { a, b -> b - a }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L), gaps.take(6))
        assertTrue(gaps.drop(5).all { it == 30_000L })
    }

    @Test fun reasons() {
        assertEquals("Stream ended, reconnecting", null.reason())
        assertEquals("HTTP 409: read only", RmngHttpException(409, "read only\nmore", "/x").reason())
        assertEquals("HTTP 502", RmngHttpException(502, "", "/x").reason())
        assertEquals("boom", IOException("boom").reason())
    }

    @Test fun followRouteReopensOnAPathChangeAndStopsForGood() = runTest {
        val routes = kotlinx.coroutines.flow.MutableStateFlow(0)
        val opens = mutableListOf<Int>()
        val job = launch {
            followRoute(
                routes = routes,
                open = {
                    opens += routes.value
                    flow { emit(routes.value); kotlinx.coroutines.awaitCancellation() }
                },
                onItem = { it < 2 },
                onFailure = { true },
            )
        }
        advanceTimeBy(10)
        // The same route again changes nothing. A new one reopens the stream on it.
        routes.value = 0
        advanceTimeBy(10)
        routes.value = 1
        advanceTimeBy(10)
        assertEquals(listOf(0, 1), opens)
        // An item that says stop ends it for good, whatever the route does next.
        routes.value = 2
        advanceTimeBy(10)
        assertTrue(job.isCompleted)
        assertEquals(listOf(0, 1, 2), opens)
    }
}
