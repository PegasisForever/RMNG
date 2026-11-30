package dev.rmng.watch.wear.ui

import dev.rmng.watch.wear.core.Handoff
import dev.rmng.watch.wear.core.PhoneHandoff
import dev.rmng.watch.wear.core.PhoneReach
import dev.rmng.watch.wear.io.PhoneOpener
import dev.rmng.watch.wear.ui.motion.HapticChoreographer
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** A phone that records each URL and answers as [answer] says. */
class FakePhone(reach: PhoneReach = PhoneReach.AVAILABLE) : PhoneOpener {
    val reachNow = MutableStateFlow(reach)
    override val reach: Flow<PhoneReach> = reachNow
    val opened = mutableListOf<String>()
    var answer: suspend () -> Unit = {}

    override suspend fun open(url: String) {
        opened += url
        answer()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneHandoffStateTest {
    private val phone = FakePhone()

    private fun TestScope.handoff(url: String? = "https://rmng.example.com", reach: PhoneReach = PhoneReach.AVAILABLE) =
        PhoneHandoffState(this, phone, { url }, HapticChoreographer.Silent).also { it.reach = reach }

    @Test fun aTapSendsTheClonesPageAndShowsTheDialogUntilItCloses() = runTest {
        val state = handoff()
        state.open("we-142")
        runCurrent()
        assertEquals(listOf("https://rmng.example.com/?clone=we-142"), phone.opened)
        assertEquals(Handoff.Opening, state.shown)
        // The dialog's 4 s ran out.
        state.dismiss(Handoff.Opening)
        assertEquals(Handoff.None, state.shown)
    }

    @Test fun noServerUrlShowsWhyAndSendsNothing() = runTest {
        val state = handoff(url = null)
        state.open("we-142")
        runCurrent()
        assertEquals(Handoff.NoServer, state.shown)
        assertEquals(emptyList<String>(), phone.opened)
    }

    @Test fun aPhoneThatIsAwayShowsNotConnectedAndSendsNothing() = runTest {
        val state = handoff(reach = PhoneReach.AWAY)
        state.open("we-142")
        runCurrent()
        assertEquals(Handoff.NoPhone, state.shown)
        assertEquals(emptyList<String>(), phone.opened)
    }

    @Test fun aLaunchThePhoneRefusesSaysItDidNotOpen() = runTest {
        phone.answer = { throw IOException("There was an error while starting remote activity.") }
        val state = handoff()
        state.open("we-142")
        runCurrent()
        assertEquals(Handoff.NotOpened, state.shown)
    }

    @Test fun aLaunchThatFailsAsThePhoneGoesAwaySaysNotConnected() = runTest {
        val state = handoff()
        phone.answer = {
            state.reach = PhoneReach.AWAY
            throw IOException("disconnected")
        }
        state.open("we-142")
        runCurrent()
        assertEquals(Handoff.NoPhone, state.shown)
    }

    @Test fun aPhoneThatNeverAnswersTimesOut() = runTest {
        phone.answer = { CompletableDeferred<Unit>().await() }
        val state = handoff()
        state.open("we-142")
        advanceTimeBy(PhoneHandoff.OPEN_TIMEOUT_MS - 1)
        runCurrent()
        assertEquals(Handoff.Opening, state.shown)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(Handoff.NotOpened, state.shown)
    }

    @Test fun aSecondTapWhileTheLaunchRunsSendsNothingMore() = runTest {
        val gate = CompletableDeferred<Unit>()
        phone.answer = { gate.await() }
        val state = handoff()
        state.open("we-142")
        runCurrent()
        state.open("we-142")
        runCurrent()
        assertEquals(1, phone.opened.size)
        gate.complete(Unit)
        runCurrent()
        // Once the phone answered, a tap opens again.
        state.dismiss(Handoff.Opening)
        state.open("we-142")
        runCurrent()
        assertEquals(2, phone.opened.size)
    }

    /** The dialog's 4 s ran out while the phone has not answered: a tap shows it again and sends nothing. */
    @Test fun aTapAfterTheDialogClosedShowsItAgainForTheSameLaunch() = runTest {
        val gate = CompletableDeferred<Unit>()
        phone.answer = { gate.await() }
        val state = handoff()
        state.open("we-142")
        runCurrent()
        state.dismiss(Handoff.Opening)
        assertEquals(Handoff.None, state.shown)
        state.open("we-142")
        runCurrent()
        assertEquals(Handoff.Opening, state.shown)
        assertEquals(1, phone.opened.size)
        gate.complete(Unit)
        runCurrent()
        assertEquals(Handoff.Opening, state.shown)
    }

    /** A tap while the server URL is read, before anything goes to the phone, shows nothing. */
    @Test fun aTapBeforeTheLaunchShowsNoDialog() = runTest {
        val gate = CompletableDeferred<Unit>()
        val state = PhoneHandoffState(this, phone, { gate.await(); null }, HapticChoreographer.Silent)
        state.open("we-142")
        runCurrent()
        state.open("we-142")
        assertEquals(Handoff.None, state.shown)
        gate.complete(Unit)
        runCurrent()
        assertEquals(Handoff.NoServer, state.shown)
    }

    @Test fun aFailureShownAfterTheOpenDialogClosedStillShows() = runTest {
        val gate = CompletableDeferred<Unit>()
        phone.answer = {
            gate.await()
            throw IOException("refused")
        }
        val state = handoff()
        state.open("we-142")
        runCurrent()
        state.dismiss(Handoff.Opening)
        gate.complete(Unit)
        runCurrent()
        assertEquals(Handoff.NotOpened, state.shown)
        // Closing another dialog leaves it.
        state.dismiss(Handoff.Opening)
        assertEquals(Handoff.NotOpened, state.shown)
        state.dismiss(Handoff.NotOpened)
        assertEquals(Handoff.None, state.shown)
    }
}
