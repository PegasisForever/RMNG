package dev.rmng.watch.wear.tile

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.SendVia
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.wear.io.Haptics
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.ui.motion.HapticChoreographer
import dev.rmng.watch.wear.ui.theme.RmngTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The Continue countdown with "Remove animations" on: the window's animation scale is 0, so
 * every animation of the screen ends on its first frame, while the reply still waits 3 s.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class QuickSendNoAnimationsTest {
    @get:Rule val rule = createComposeRule(
        effectContext = object : MotionDurationScale {
            override val scaleFactor = 0f
        },
    )

    private val idle = AgentSession("s1", Agent.CLAUDE, title = "Fix the login redirect loop", status = SessionStatus.IDLE, send = SendVia.TMUX)
    private var buzzes = 0

    /** The digit counts the seconds the reply really waits, with a tick at 2 and at 1. */
    @Test fun theCountdownCountsWholeSeconds() {
        val api = FakeSessionsApi(listOf(idle))
        val haptics = HapticChoreographer(Haptics(ApplicationProvider.getApplicationContext()) { buzzes++; false })
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val scope = rememberCoroutineScope()
            val sender = remember { QuickSender(api, "we-142", scope).also { it.start() } }
            val stage by sender.stage.collectAsState()
            RmngTheme(haptics) {
                QuickSendScreen(stage, "Fix login redirect", sender::undo, sender::retry, onOpen = {}, onDone = {})
            }
        }
        rule.mainClock.advanceTimeBy(100)
        rule.onNodeWithContentDescription("Sending in 3").assertExists()
        rule.mainClock.advanceTimeBy(1_200)
        rule.onNodeWithContentDescription("Sending in 2").assertExists()
        assertEquals(1, buzzes)
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithContentDescription("Sending in 1").assertExists()
        assertEquals(2, buzzes)
        assertEquals(emptyList<String>(), api.sends)
    }
}
