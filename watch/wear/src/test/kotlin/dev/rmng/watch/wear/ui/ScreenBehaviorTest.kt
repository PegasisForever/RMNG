package dev.rmng.watch.wear.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.compose.foundation.BasicSwipeToDismissBox
import androidx.wear.compose.foundation.rememberSwipeToDismissBoxState
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.wear.core.Link
import dev.rmng.watch.wear.data.FleetLive
import dev.rmng.watch.wear.io.Haptics
import dev.rmng.watch.wear.net.LinkStatus
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.shots.ShotData
import dev.rmng.watch.wear.shots.Watch
import dev.rmng.watch.wear.ui.motion.ExpandOrigin
import dev.rmng.watch.wear.ui.motion.HapticChoreographer
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import dev.rmng.watch.wear.ui.motion.coveredBy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Screen behavior that has broken before: gestures, lists that change under a screen, haptics. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class ScreenBehaviorTest {
    @get:Rule val rule = createComposeRule()

    private val now = 1_764_400_000_000L

    /**
     * Swipes right on [content] inside the box SwipeDismissableNavHost wraps each screen in
     * below API 36, and returns how often it was dismissed.
     */
    private fun dismissals(content: @Composable () -> Unit): Int {
        var dismissed = 0
        rule.setContent {
            Watch {
                val state = rememberSwipeToDismissBoxState()
                BasicSwipeToDismissBox(onDismissed = { dismissed++ }, state = state) { isBackground ->
                    if (isBackground) Box(Modifier.fillMaxSize()) else Box(Modifier.fillMaxSize().testTag("screen")) { content() }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("screen").performTouchInput { swipeRight() }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(2_000)
        rule.waitForIdle()
        return dismissed
    }

    @Test fun aScreenshotAtItsFittedSizeIsSwipedAway() {
        val image = Bitmap.createBitmap(912, 570, Bitmap.Config.ARGB_8888).asImageBitmap()
        assertEquals(1, dismissals { ScreenshotView("we-142", ShotUi(image), onRefresh = {}) })
    }

    @Test fun aScreenshotErrorIsSwipedAway() {
        assertEquals(1, dismissals { ScreenshotView("we-142", ShotUi(error = "HTTP 502: no display"), onRefresh = {}) })
    }

    /** The third account is selected when the list drops to two: the center fades to the first. */
    @Test fun usageSurvivesAShorterAccountList() {
        var accounts by mutableStateOf(ShotData.accounts.take(3))
        rule.setContent { Watch { UsageView(accounts, now) } }
        rule.waitForIdle()
        val team = hasContentDescription("team: 41 percent")
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(team)
        rule.onNode(team).performClick()
        rule.waitForIdle()
        accounts = ShotData.accounts.take(2)
        rule.waitForIdle()
        rule.onNodeWithContentDescription("personal: 93 percent").assertExists()
    }

    /**
     * Twelve accounts: the other eleven are rows, the last one reachable too, and the crown
     * ticks as rows pass the middle. A tap on the last row selects it: it leaves the rows for
     * the center, and the list goes back to the top.
     */
    @Test fun usageReachesEveryAccount() {
        var items = 0
        val feedback = object : CrownFeedback {
            override fun item(deviceId: Int) {
                items++
            }

            override fun limit(deviceId: Int, atStart: Boolean) = Unit
        }
        rule.setContent { Watch { CompositionLocalProvider(LocalCrownFeedback provides feedback) { UsageView(ShotData.manyAccounts, now) } } }
        rule.waitForIdle()
        repeat(20) {
            rule.onNode(hasScrollToIndexAction()).performRotaryScrollInput { rotateToScrollVertically(60f) }
            rule.mainClock.advanceTimeBy(16)
        }
        rule.waitForIdle()
        assertTrue("the crown ticks per row, $items", items >= 4)
        val spare = hasContentDescription("spare: 0 percent")
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(spare)
        rule.onNode(spare).performClick()
        rule.waitForIdle()
        rule.onAllNodes(spare).assertCountEquals(0)
        // The center's line: the label, with no reset time to show.
        rule.onNodeWithText("spare").assertExists()
    }

    /** Two processes on one session id: one card, and no duplicate lazy list key. */
    @Test fun sessionsWithASharedIdShowOneCard() {
        val first = AgentSession("49a5c1f2", Agent.CLAUDE, title = "First process", status = SessionStatus.IDLE, since = now - 60_000)
        val second = first.copy(title = "Second process", since = now - 120_000)
        rule.mainClock.autoAdvance = false
        rule.setContent { Watch { SessionsView(SessionsUi(listOf(first, second)), "we-142", now, onSession = {}) } }
        rule.mainClock.advanceTimeBy(1_500)
        rule.onNodeWithText("First process").assertExists()
        rule.onAllNodesWithText("Second process").assertCountEquals(0)
    }

    /**
     * How many haptics the fleet plays when a clone starts to need the operator, with the fleet
     * [covered] by a clone screen or not.
     */
    private fun fleetBuzzes(covered: Boolean): Int {
        var plays = 0
        val haptics = HapticChoreographer(Haptics(ApplicationProvider.getApplicationContext()) { plays++; false })
        var summary by mutableStateOf(ShotData.fleet)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            Watch {
                CompositionLocalProvider(LocalHaptics provides haptics) {
                    FleetView(summary, now - 60_000, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), now, {}, {}, {}, covered = covered)
                }
            }
        }
        rule.mainClock.advanceTimeBy(1_600)
        summary = ShotData.fleetAlert
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(1_500)
        return plays
    }

    @Test fun theRingPlaysTheAttentionBuzzOnScreen() {
        assertEquals(1, fleetBuzzes(covered = false))
    }

    /** Covered, the fleet gives up the buzz claim, and FleetRepository plays it: the ring must not too. */
    @Test fun aCoveredRingLeavesTheAttentionBuzzToTheRepository() {
        assertEquals(0, fleetBuzzes(covered = true))
    }

    /** How red the middle of a red screen under an overlay at [cover] draws, 0 to 1, over black. */
    private fun redUnder(cover: Float): Float {
        val origin = ExpandOrigin()
        rule.setContent {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                Box(Modifier.fillMaxSize().coveredBy(origin).background(Color.Red))
            }
        }
        rule.runOnIdle { origin.cover = cover }
        val image = rule.onRoot().captureToImage()
        return image.toPixelMap()[image.width / 2, image.height / 2].red
    }

    /** From API 36 a screen under an opaque overlay draws nothing, and the first back frame shows it again. */
    @Test fun aHiddenScreenDrawsNothingFromApi36() {
        assertEquals(0f, redUnder(1f), 0.01f)
    }

    @Test fun aScreenDrawsAgainAsTheCoverLowers() {
        assertTrue(redUnder(0.99f) > 0.4f)
    }

    /** On API 35 the swipe to dismiss slides the overlay off at full cover: the screen under it stays drawn. */
    @Config(sdk = [35])
    @Test fun aHiddenScreenStillDrawsOnApi35() {
        assertEquals(0.45f, redUnder(1f), 0.02f)
    }
}
