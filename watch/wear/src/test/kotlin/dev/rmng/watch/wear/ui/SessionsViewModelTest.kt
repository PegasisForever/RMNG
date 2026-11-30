package dev.rmng.watch.wear.ui

import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** The sessions poll, and how it holds still while a session is open over the list. */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionsViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val sessions = listOf(AgentSession("a", Agent.CLAUDE), AgentSession("b", Agent.CODEX))
    private var calls = 0

    /** A list whose every load takes [LOAD_MS], as the network does. */
    private val vm by lazy {
        SessionsViewModel {
            calls++
            delay(LOAD_MS)
            sessions
        }
    }

    @Before fun main() = Dispatchers.setMain(dispatcher)

    @After fun reset() = Dispatchers.resetMain()

    /** Shows the list, as collectAsStateWithLifecycle does. */
    private fun TestScope.show() = backgroundScope.launch { vm.state.collect {} }

    @Test fun itPollsWhileShown() = runTest(dispatcher) {
        show()
        runCurrent()
        advanceTimeBy(LOAD_MS + 2 * SessionsViewModel.POLL_MS + LOAD_MS + 1)
        assertEquals(3, calls)
        assertEquals(sessions, vm.state.value.sessions)
    }

    /** Paused with a list, it holds still, and it polls again at once when the session closes. */
    @Test fun aLoadedListHoldsStillWhilePaused() = runTest(dispatcher) {
        show()
        runCurrent()
        advanceTimeBy(LOAD_MS + 1)
        assertEquals(1, calls)
        vm.pause(true)
        advanceTimeBy(10 * SessionsViewModel.POLL_MS)
        assertEquals(1, calls)
        vm.pause(false)
        runCurrent()
        assertEquals(2, calls)
    }

    /**
     * A session restored over the list after the process died: the list pauses during its
     * first load, and loads once so the deck knows the session's neighbors.
     */
    @Test fun aListPausedBeforeItsFirstLoadLoadsOnce() = runTest(dispatcher) {
        show()
        runCurrent()
        assertEquals(1, calls)
        vm.pause(true)
        runCurrent()
        assertNull(vm.state.value.sessions)
        advanceTimeBy(LOAD_MS + 1)
        assertEquals(sessions, vm.state.value.sessions)
        advanceTimeBy(10 * SessionsViewModel.POLL_MS)
        // The first load, cut short by the pause, and the one load while paused.
        assertEquals(2, calls)
    }

    /**
     * Dimmed in ambient, the screen shows news only on a tick: the list loads once per tick
     * instead of every 3 s, and polls again at once on wake.
     */
    @Test fun aDimmedListLoadsOncePerTick() = runTest(dispatcher) {
        show()
        runCurrent()
        advanceTimeBy(LOAD_MS + 1)
        assertEquals(1, calls)
        vm.dimmed(0)
        advanceTimeBy(LOAD_MS + 10 * SessionsViewModel.POLL_MS)
        assertEquals(2, calls)
        vm.dimmed(1)
        advanceTimeBy(LOAD_MS + 10 * SessionsViewModel.POLL_MS)
        assertEquals(3, calls)
        vm.dimmed(null)
        runCurrent()
        assertEquals(4, calls)
        advanceTimeBy(LOAD_MS + SessionsViewModel.POLL_MS + LOAD_MS + 1)
        assertEquals(5, calls)
        assertEquals(sessions, vm.state.value.sessions)
    }

    /** A session open over a dimmed list: the list holds still, as it does while lit. */
    @Test fun aPausedListHoldsStillThroughTicks() = runTest(dispatcher) {
        show()
        runCurrent()
        advanceTimeBy(LOAD_MS + 1)
        vm.pause(true)
        vm.dimmed(0)
        advanceTimeBy(10 * SessionsViewModel.POLL_MS)
        vm.dimmed(1)
        advanceTimeBy(10 * SessionsViewModel.POLL_MS)
        assertEquals(1, calls)
    }

    private companion object {
        const val LOAD_MS = 400L
    }
}
