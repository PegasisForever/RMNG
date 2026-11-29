package dev.rmng.watch.phone

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The relay's pipe count, which keeps the "Relaying to the watch" service up while it is over
 * 0. Each pipe here is wired the way RelayHub.open wires one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PipesTest {
    private fun TestScope.pipe(pipes: Pipes<String>, key: String, body: suspend () -> Unit): Job {
        val job = launch(start = CoroutineStart.LAZY) {
            try {
                body()
            } finally {
                pipes.ended(key, coroutineContext.job)
            }
        }
        pipes.start(key, job)
        return job
    }

    @Test fun aPipeThatEndsLeavesTheCount() = runTest {
        val pipes = Pipes<String>()
        val serverEnds = CompletableDeferred<Unit>()
        pipe(pipes, "a") { serverEnds.await() }
        runCurrent()
        assertEquals(1, pipes.open.value)
        serverEnds.complete(Unit)
        runCurrent()
        assertEquals(0, pipes.open.value)
    }

    @Test fun closeStopsThePipeAndLeavesTheCount() = runTest {
        val pipes = Pipes<String>()
        val job = pipe(pipes, "a") { awaitCancellation() }
        pipe(pipes, "b") { awaitCancellation() }
        runCurrent()
        assertEquals(2, pipes.open.value)
        pipes.close("a")
        runCurrent()
        assertTrue(job.isCancelled)
        assertEquals(1, pipes.open.value)
        pipes.close("b")
        runCurrent()
        assertEquals(0, pipes.open.value)
    }

    @Test fun aSecondPipeForTheSameKeyReplacesTheFirst() = runTest {
        val pipes = Pipes<String>()
        val first = pipe(pipes, "a") { awaitCancellation() }
        runCurrent()
        val serverEnds = CompletableDeferred<Unit>()
        pipe(pipes, "a") { serverEnds.await() }
        runCurrent()
        assertTrue(first.isCancelled)
        // The first pipe's end does not drop the second from the count.
        assertEquals(1, pipes.open.value)
        serverEnds.complete(Unit)
        runCurrent()
        assertEquals(0, pipes.open.value)
    }
}
