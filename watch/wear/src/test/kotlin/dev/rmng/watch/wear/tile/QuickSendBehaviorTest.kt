package dev.rmng.watch.wear.tile

import android.content.Intent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.RmngHttpException
import dev.rmng.watch.shared.SendVia
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.wear.io.Haptics
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.ui.theme.RmngTheme
import dev.rmng.watch.wear.ui.motion.HapticChoreographer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config

/** The Continue screen driving a real [QuickSender] on the test's clock. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class QuickSendBehaviorTest {
    @get:Rule val rule = createComposeRule()

    private val idle = AgentSession("s1", Agent.CLAUDE, title = "Fix the login redirect loop", status = SessionStatus.IDLE, send = SendVia.TMUX)
    private var done = 0
    private val opened = mutableListOf<Boolean>()
    private var buzzes = 0

    private fun show(api: FakeSessionsApi) {
        val haptics = HapticChoreographer(Haptics(ApplicationProvider.getApplicationContext()) { buzzes++; false })
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val scope = rememberCoroutineScope()
            val sender = remember { QuickSender(api, "we-142", scope).also { it.start() } }
            val stage by sender.stage.collectAsState()
            RmngTheme(haptics) {
                QuickSendScreen(stage, "Fix login redirect", sender::undo, sender::retry, onOpen = { opened += it }, onDone = { done++ })
            }
        }
        rule.mainClock.advanceTimeBy(100)
    }

    /** A launch with no clone id (not from the tile) sends nothing and closes. */
    @Test fun withoutACloneTheScreenClosesAtOnce() {
        val activity = Robolectric.buildActivity(QuickSendActivity::class.java, Intent()).setup().get()
        assertTrue(activity.isFinishing)
    }

    @Test fun undoStopsTheReplyAndClosesTheScreen() {
        val api = FakeSessionsApi(listOf(idle))
        show(api)
        rule.onNodeWithContentDescription("Sending in 3").assertExists()
        rule.mainClock.advanceTimeBy(1_500)
        rule.onNodeWithText("Undo").performClick()
        rule.mainClock.advanceTimeBy(5_000)
        assertEquals(emptyList<String>(), api.sends)
        assertEquals(1, done)
    }

    /** Two ticks as the countdown passes 2 and 1, then the delivered haptic with the check. */
    @Test fun theCountdownSendsContinueConfirmsAndCloses() {
        val api = FakeSessionsApi(listOf(idle))
        show(api)
        rule.mainClock.advanceTimeBy(QuickSend.COUNTDOWN_MS)
        rule.mainClock.advanceTimeBy(200)
        assertEquals(listOf("we-142 s1 continue next"), api.sends)
        rule.onNodeWithText("Typed into tmux").assertExists()
        rule.onNodeWithText("to Fix the login redirect loop").assertExists()
        rule.mainClock.advanceTimeBy(SENT_HOLD_MS)
        assertEquals(1, done)
        assertEquals(3, buzzes)
    }

    @Test fun aDialogOpensTheCloneAtThatSessionWithoutSending() {
        val api = FakeSessionsApi(listOf(idle, idle.copy(id = "s2", status = SessionStatus.WAITING)))
        show(api)
        rule.mainClock.advanceTimeBy(5_000)
        assertEquals(listOf(true), opened)
        assertEquals(emptyList<String>(), api.sends)
    }

    @Test fun aRefusedReplyOffersRetryAndOpen() {
        val api = FakeSessionsApi(listOf(idle), sendError = RmngHttpException(409, "the session has a dialog open (input needed)", "/message"))
        show(api)
        rule.mainClock.advanceTimeBy(QuickSend.COUNTDOWN_MS + 500)
        rule.onNodeWithText("Not sent").assertExists()
        rule.onNodeWithText("The session has a dialog open (input needed)").assertExists()
        api.sendError = null
        rule.onNodeWithText("Retry").performClick()
        rule.mainClock.advanceTimeBy(300)
        // Retry reads the sessions again and counts down again, with Undo.
        assertEquals(2, api.lists)
        assertEquals(1, api.sends.size)
        rule.onNodeWithContentDescription("Sending in 3").assertExists()
        rule.onNodeWithText("Undo").assertExists()
        rule.mainClock.advanceTimeBy(QuickSend.COUNTDOWN_MS)
        assertEquals(2, api.sends.size)
        rule.onNodeWithText("Typed into tmux").assertExists()
    }

    @Test fun aReplyThatMayHaveGoneOutOffersOnlyOpen() {
        val api = FakeSessionsApi(listOf(idle), sendError = RmngHttpException(504, "relay: the server did not answer in time", "/message"))
        show(api)
        rule.mainClock.advanceTimeBy(QuickSend.COUNTDOWN_MS + 500)
        rule.onNodeWithText("Maybe sent").assertExists()
        rule.onNodeWithText("Retry").assertDoesNotExist()
        rule.onNodeWithText("Open").performClick()
        assertEquals(listOf(false), opened)
    }
}
