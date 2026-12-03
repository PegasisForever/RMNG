package dev.rmng.watch.wear.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.core.DeskSwitch
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.io.Haptics
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.shots.ShotData
import dev.rmng.watch.wear.shots.Watch
import dev.rmng.watch.wear.ui.motion.HapticChoreographer
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The desk remote: the crown steps through the fleet's clones with a tick, and a rest of
 * [DeskSwitch.REST_MS] switches the desk, one switch at a time. Robolectric plays no haptics:
 * the tests record what the screen asks to play. The fleet's order is we-142 and we-155 (need
 * you), we-160, we-161, we-163 and we-170 (working), then we-120, we-118 and we-101.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class RemoteBehaviorTest {
    @get:Rule val rule = createComposeRule()

    private class Recorder : CrownFeedback {
        var items = 0
        val limits = mutableListOf<Boolean>()

        override fun item(deviceId: Int) {
            items++
        }

        override fun limit(deviceId: Int, atStart: Boolean) {
            limits += atStart
        }
    }

    private val feedback = Recorder()
    private val played = mutableListOf<Haptic>()
    private val sent = mutableListOf<String>()
    private val opened = mutableListOf<String>()
    private val gestures = PinchGestures(enabled = true, record = true)

    /** Holds each switch until it completes, when set. */
    private var gate: CompletableDeferred<Unit>? = null
    private var failure: Exception? = null
    private var summary by mutableStateOf(ShotData.fleet.copy(selected = "we-161"))
    private var ambient: FakeAmbientModeManager? = null

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    private fun show(start: WatchSummary = summary) {
        summary = start
        val haptics = HapticChoreographer(Haptics.recording({ true }) { played += it })
        rule.setContent {
            Watch(ambient) {
                CompositionLocalProvider(LocalHaptics provides haptics, LocalCrownFeedback provides feedback, LocalPinch provides gestures) {
                    RemoteView(
                        summary,
                        activate = { id ->
                            sent += id
                            gate?.await()
                            failure?.let { throw it }
                        },
                        onClone = { opened += it },
                    )
                }
            }
        }
        rule.mainClock.advanceTimeBy(100)
    }

    /** One crown event of [px]: 36 dp is 72 px on this screen, so 80 px is one clone. */
    private fun turn(px: Float = 80f) {
        rule.onRoot().performRotaryScrollInput { rotateToScrollVertically(px) }
        rule.mainClock.advanceTimeBy(16)
    }

    private fun shows(text: String) = rule.onNodeWithText(text).assertExists()

    @Test fun itOpensOnTheDesksSelection() {
        show()
        shows("Watch summary route")
        shows("On desk")
    }

    @Test fun withNoSelectionItOpensOnTheFirstClone() {
        show(ShotData.fleet)
        shows("Fix login redirect")
        shows("Nothing on desk")
    }

    @Test fun aTurnStepsOneCloneWithATickAndARestSwitchesTheDesk() {
        show()
        turn()
        shows("Session transcript view")
        assertEquals(1, feedback.items)
        rule.mainClock.advanceTimeBy(DeskSwitch.REST_MS - 100)
        assertEquals("not before the rest", emptyList<String>(), sent)
        rule.mainClock.advanceTimeBy(200)
        assertEquals(listOf("we-163"), sent)
        rule.mainClock.advanceTimeBy(100)
        shows("On desk")
        assertEquals(listOf(Haptic.CONFIRM), played)
    }

    @Test fun aQuickTurnSwitchesOnlyWhereTheCrownRests() {
        show()
        repeat(3) {
            turn()
            rule.mainClock.advanceTimeBy(100)
        }
        shows("Pixel Watch client")
        assertEquals(3, feedback.items)
        rule.mainClock.advanceTimeBy(DeskSwitch.REST_MS + 100)
        assertEquals(listOf("we-120"), sent)
    }

    @Test fun oneSwitchRunsAtATimeAndTheLatestRestWins() {
        gate = CompletableDeferred()
        show()
        turn()
        rule.mainClock.advanceTimeBy(DeskSwitch.REST_MS + 100)
        assertEquals(listOf("we-163"), sent)
        shows("Showing on desk")
        turn()
        rule.mainClock.advanceTimeBy(DeskSwitch.REST_MS + 100)
        turn()
        rule.mainClock.advanceTimeBy(DeskSwitch.REST_MS + 100)
        assertEquals("one in flight", listOf("we-163"), sent)
        gate!!.complete(Unit)
        rule.mainClock.advanceTimeBy(100)
        assertEquals(listOf("we-163", "we-120"), sent)
        shows("On desk")
        // The switch the remote had left behind plays nothing.
        assertEquals(listOf(Haptic.CONFIRM), played)
    }

    @Test fun aFailedSwitchSaysWhyWithAHeavyClick() {
        failure = IOException("Phone not reachable")
        show()
        turn()
        rule.mainClock.advanceTimeBy(DeskSwitch.REST_MS + 200)
        shows("Not shown: Phone not reachable")
        assertEquals(listOf(Haptic.HEAVY), played)
        // It does not try again on its own.
        rule.mainClock.advanceTimeBy(2_000)
        assertEquals(listOf("we-163"), sent)
    }

    @Test fun theSummaryMovesTheDeskLine() {
        show()
        summary = summary.copy(selected = "we-142")
        rule.mainClock.advanceTimeBy(100)
        shows("Desk: Fix login redirect")
        rule.mainClock.advanceTimeBy(2_000)
        assertEquals("another desk's pick is not fought", emptyList<String>(), sent)
    }

    @Test fun theEndsBumpOncePerTurn() {
        show(summary.copy(selected = "we-142"))
        turn(-80f)
        turn(-80f)
        assertEquals(listOf(true), feedback.limits)
        assertEquals(0, feedback.items)
        shows("Fix login redirect")
    }

    @Test fun aTapOpensTheClone() {
        show()
        rule.onNodeWithText("Watch summary route").performClick()
        rule.mainClock.advanceTimeBy(100)
        assertEquals(listOf("we-161"), opened)
    }

    @Test fun aDoublePinchOpensTheCloneShown() {
        show()
        turn()
        rule.mainClock.advanceTimeBy(400)
        assertEquals(listOf("open Session transcript view"), gestures.labels)
        gestures.pinch()
        rule.mainClock.advanceTimeBy(100)
        assertEquals(listOf("we-163"), opened)
    }

    @Test fun inAmbientTheCrownMovesNothing() {
        ambient = FakeAmbientModeManager()
        show()
        ambient!!.enter()
        rule.mainClock.advanceTimeBy(100)
        turn()
        rule.mainClock.advanceTimeBy(DeskSwitch.REST_MS + 200)
        shows("Watch summary route")
        assertEquals(0, feedback.items)
        assertEquals(emptyList<String>(), sent)
        assertTrue("no pinch on the dimmed screen", gestures.labels.isEmpty())
    }
}
