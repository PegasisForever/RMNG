package dev.rmng.watch.wear.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.wear.face.FaceState
import dev.rmng.watch.wear.face.FaceState.Working.Step
import dev.rmng.watch.wear.io.Haptics
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.shots.Watch
import dev.rmng.watch.wear.ui.motion.HapticChoreographer
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The Settings watch face entry on screen: what a tap sends, and when it buzzes. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class FaceEntryBehaviorTest {
    @get:Rule val rule = createComposeRule()

    private val actions = mutableListOf<FaceAction>()
    private var plays = 0
    private var state by mutableStateOf<FaceState>(FaceState.Hidden)

    /** The clock steps only when a test moves it: a spinning glyph never lets Compose idle. */
    private fun show(first: FaceState) {
        state = first
        rule.mainClock.autoAdvance = false
        val haptics = HapticChoreographer(Haptics(ApplicationProvider.getApplicationContext()) { plays++; false })
        rule.setContent {
            Watch {
                CompositionLocalProvider(LocalHaptics provides haptics) {
                    ListScreen { spec ->
                        item { Title("Settings", spec) }
                        faceItems(state, spec) { actions += it }
                    }
                }
            }
        }
        rule.mainClock.advanceTimeBy(800)
    }

    private fun moveTo(next: FaceState) {
        state = next
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(1_500)
    }

    @Test fun hiddenShowsNoSection() {
        show(FaceState.Hidden)
        rule.onNodeWithText("Watch face").assertDoesNotExist()
    }

    @Test fun aTapOnReadyInstalls() {
        show(FaceState.Ready)
        rule.onNodeWithText("Watch face").assertExists()
        rule.onNodeWithText("Install RMNG watch face").performClick()
        assertEquals(listOf(FaceAction.INSTALL), actions)
    }

    @Test fun aTapWhileWorkingDoesNothing() {
        show(FaceState.Working(Step.ADDING))
        rule.onNodeWithText("Installing watch face").performClick()
        assertEquals(emptyList<FaceAction>(), actions)
    }

    @Test fun afterOnePromptATapOpensTheAppSettings() {
        show(FaceState.NeedsPermission(canAsk = false))
        rule.onNodeWithText("Allow it in RMNG's app settings").performClick()
        assertEquals(listOf(FaceAction.OPEN_SETTINGS), actions)
    }

    @Test fun theEntryFollowsTheStateAsItChanges() {
        show(FaceState.Ready)
        moveTo(FaceState.Working(Step.ADDING))
        rule.onNodeWithText("Installing watch face").assertExists()
        rule.onNodeWithText("Install RMNG watch face").assertDoesNotExist()
        moveTo(FaceState.Failed("The watch refused the face's token"))
        rule.onNodeWithText("The watch refused the face's token").performClick()
        assertEquals(listOf(FaceAction.INSTALL), actions)
    }

    @Test fun finishedWorkConfirmsWithOneBuzz() {
        show(FaceState.Working(Step.ACTIVATING))
        moveTo(FaceState.Installed(active = true, canActivate = false))
        assertEquals(1, plays)
    }

    @Test fun failedWorkBuzzesHeavyOnce() {
        show(FaceState.Working(Step.ADDING))
        moveTo(FaceState.Failed("The watch face service did not answer"))
        assertEquals(1, plays)
    }

    /** Opening Settings reads the watch: finding the face installed is not news, so no buzz. */
    @Test fun aCheckThatFindsTheFaceDoesNotBuzz() {
        show(FaceState.Checking)
        moveTo(FaceState.Installed(active = true, canActivate = false))
        rule.onNodeWithText("Your watch face now").assertExists()
        assertEquals(0, plays)
    }
}
