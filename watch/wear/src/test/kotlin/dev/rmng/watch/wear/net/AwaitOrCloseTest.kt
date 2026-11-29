package dev.rmng.watch.wear.net

import com.google.android.gms.tasks.TaskCompletionSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A Data Layer channel that opens after the watch stopped waiting for it is closed, not left piping. */
@OptIn(ExperimentalCoroutinesApi::class)
class AwaitOrCloseTest {
    @Test fun anOpenThatCompletesAfterTheCallerWasCancelledIsClosed() = runTest {
        val open = TaskCompletionSource<String>()
        val closed = mutableListOf<String>()
        val caller = launch { awaitOrClose(open.task, 20_000) { closed += it } }
        runCurrent()
        caller.cancel()
        runCurrent()
        assertEquals(emptyList<String>(), closed)

        open.setResult("channel")
        assertEquals(listOf("channel"), closed)
    }

    @Test fun anOpenThatCompletesAfterTheTimeoutIsClosed() = runTest {
        val open = TaskCompletionSource<String>()
        val closed = mutableListOf<String>()
        val result = async { awaitOrClose(open.task, 20_000) { closed += it } }
        advanceTimeBy(20_001)
        assertNull(result.await())

        open.setResult("channel")
        assertEquals(listOf("channel"), closed)
    }

    @Test fun anOpenThatCompletesInTimeIsHandedOverAndNotClosed() = runTest {
        val open = TaskCompletionSource<String>()
        val closed = mutableListOf<String>()
        val result = async { awaitOrClose(open.task, 20_000) { closed += it } }
        runCurrent()
        open.setResult("channel")
        assertEquals("channel", result.await())
        assertEquals(emptyList<String>(), closed)
    }
}
