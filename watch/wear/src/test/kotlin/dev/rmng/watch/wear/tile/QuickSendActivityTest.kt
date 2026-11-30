package dev.rmng.watch.wear.tile

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.SendVia
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.wear.DeepLink
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.shots.Screens
import java.io.IOException
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A later tap on the tile's Continue while its screen is still there: Android brings the old
 * task back, and the screen must run the new tap's clone, never the old one's. No server
 * answers the activity's own reads. The test holds the frame clock, so the comet that runs while
 * a session is found does not keep the looper busy.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class QuickSendActivityTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val idle = AgentSession("s1", Agent.CLAUDE, title = "Fix the login redirect loop", status = SessionStatus.IDLE, send = SendVia.TMUX)

    /** Another app's launch: the clone, and the key only when it has one. */
    private fun launch(clone: String, key: String?) =
        Intent(context, QuickSendActivity::class.java).putExtra(DeepLink.EXTRA_CLONE_ID, clone).putExtra(ContinueKey.EXTRA, key)

    /** The tile's tap: the clone and this install's key. */
    private fun tap(clone: String) = launch(clone, ContinueKey.of(context))

    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private val QuickSendActivity.clone get() = vm.run.value?.sender?.clone

    @Test fun aTapForAnotherCloneRunsThatClone() {
        val c = Robolectric.buildActivity(QuickSendActivity::class.java, tap("we-142")).setup()
        val first = c.get().vm.run.value!!.sender
        c.newIntent(tap("we-155"))
        assertEquals("we-155", c.get().clone)
        // The first Continue stopped before it could send.
        assertTrue(first.stage.value.ended)
        assertFalse(c.get().isFinishing)
        c.pause().stop().destroy()
    }

    /**
     * Another app starts the exported screen with a clone it knows: no Continue runs, so nothing
     * is sent, and the clone opens in the app instead. A wrong key does no better than none.
     */
    @Test fun aLaunchWithoutTheTilesKeySendsNothing() {
        ContinueKey.of(context)
        for (key in listOf(null, "", "not-the-key")) {
            val c = Robolectric.buildActivity(QuickSendActivity::class.java, launch("we-142", key)).setup()
            assertNull(c.get().vm.run.value)
            assertTrue(c.get().isFinishing)
            val opened = checkNotNull(shadowOf(c.get()).nextStartedActivity) { "key $key opened nothing" }
            assertEquals(DeepLink.Target.Clone("we-142", openWaiting = false), DeepLink.target(opened))
            c.pause().stop().destroy()
        }
    }

    /** A launch without the key that reaches a running screen leaves its Continue alone. */
    @Test fun aLaterLaunchWithoutTheKeyChangesNothing() {
        val c = Robolectric.buildActivity(QuickSendActivity::class.java, tap("we-142")).setup()
        val first = c.get().vm.run.value!!
        // A tile tap for another clone would replace it, so this one was ignored.
        c.newIntent(launch("we-155", "not-the-key"))
        assertSame(first, c.get().vm.run.value)
        assertEquals("we-142", c.get().clone)
        c.pause().stop().destroy()
    }

    /** Rebuilt after the process ended, the screen starts nothing from its old tap and closes. */
    @Test fun aScreenRebuiltAfterTheProcessEndedStartsNothing() {
        val c = Robolectric.buildActivity(QuickSendActivity::class.java, tap("we-142")).setup(Bundle())
        assertNull(c.get().vm.run.value)
        assertTrue(c.get().isFinishing)
    }

    /** A new tap that reaches the rebuilt screen before it resumes runs: that tap's clone, not the old one. */
    @Test fun aRebuiltScreenRunsTheNewTap() {
        val c = Robolectric.buildActivity(QuickSendActivity::class.java, tap("we-142"))
            .create(Bundle()).start().postCreate(Bundle())
        c.newIntent(tap("we-155"))
        c.resume()
        assertEquals("we-155", c.get().clone)
        assertFalse(c.get().isFinishing)
        c.pause().stop().destroy()
    }

    /** An ended Continue does not stay hidden for the next tap: it closes when the screen stops. */
    @Test fun anEndedContinueClosesWhenTheScreenStops() {
        val c = Robolectric.buildActivity(QuickSendActivity::class.java, tap("we-142")).setup()
        c.get().vm.run.value!!.sender.undo()
        assertTrue(c.get().vm.run.value!!.sender.stage.value.ended)
        c.pause().stop()
        assertTrue(c.get().isFinishing)
        c.destroy()
    }

    /** The view model's rules, on a fake server: a tap for the running clone keeps its countdown. */
    @Test fun aTapForTheRunningCloneKeepsItsCountdown() {
        val api = FakeSessionsApi(listOf(idle))
        val vm = QuickSendViewModel(context.graph, api)
        vm.begin("we-142")
        idleFor(100)
        val first = vm.run.value!!
        assertEquals(QuickStage.Counting(idle), first.sender.stage.value)
        vm.begin("we-142")
        assertSame(first, vm.run.value)
        assertEquals(1, api.lists)
        // Another clone: the first stops and only the new one sends.
        vm.begin("we-155")
        assertEquals(QuickStage.Undone, first.sender.stage.value)
        idleFor(QuickSend.COUNTDOWN_MS + 1_000)
        assertEquals(listOf("we-155 s1 continue next"), api.sends)
    }

    /** A tap after a failure starts over for that clone, from a new sessions read. */
    @Test fun aTapAfterAFailureStartsOver() {
        val api = FakeSessionsApi(listOf(idle), sessionsError = IOException("unreachable"))
        val vm = QuickSendViewModel(context.graph, api)
        vm.begin("we-142")
        idleFor(100)
        val failed = vm.run.value!!
        assertTrue(failed.sender.stage.value is QuickStage.Failed)
        api.sessionsError = null
        vm.begin("we-142")
        idleFor(100)
        assertTrue(vm.run.value !== failed)
        assertEquals(2, api.lists)
        assertEquals(QuickStage.Counting(idle), vm.run.value!!.sender.stage.value)
    }
}
