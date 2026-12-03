package dev.rmng.watch.wear.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.click
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.shots.SessionData
import dev.rmng.watch.wear.shots.TalkData
import dev.rmng.watch.wear.shots.Watch
import dev.rmng.watch.wear.core.SessionUi
import dev.rmng.watch.wear.talk.Countdown
import dev.rmng.watch.wear.talk.TalkFailure
import dev.rmng.watch.wear.talk.TalkPhase
import dev.rmng.watch.wear.talk.TalkUi
import dev.rmng.watch.wear.talk.Turn
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The call screen's taps and pinches, and Talk's way in from the session screen. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class TalkBehaviorTest {
    @get:Rule val rule = createComposeRule()

    private val gestures = PinchGestures(enabled = true, record = true)
    private val ambient = FakeAmbientModeManager()
    private var ui by mutableStateOf(TalkData.live)
    private val did = mutableListOf<String>()
    private val actions = TalkActions(
        end = { did += "end" },
        interrupt = { did += "interrupt" },
        confirm = { did += "confirm" },
        cancel = { did += "cancel" },
        undo = { did += "undo" },
        retry = { did += "retry" },
    )

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    private fun show(start: TalkUi) {
        ui = start
        rule.setContent {
            Watch(ambient) {
                CompositionLocalProvider(LocalPinch provides gestures) {
                    TalkView(ui = ui, session = TalkData.session, level = { 0f }, actions = actions)
                }
            }
        }
        settle()
    }

    private fun settle(ms: Long = 800) {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(ms)
    }

    @Test fun endEndsTheCall() {
        show(TalkData.live)
        rule.onNode(hasContentDescription("End the call")).performClick()
        assertEquals(listOf("end"), did)
    }

    @Test fun aTapWhileGeminiTalksInterruptsIt() {
        show(TalkData.live)
        rule.onRoot().performTouchInput { click(center) }
        assertEquals("nothing to interrupt", emptyList<String>(), did)
        assertEquals(emptyList<String>(), gestures.labels)
        ui = ui.copy(turn = Turn.MODEL)
        settle()
        rule.onRoot().performTouchInput { click(androidx.compose.ui.geometry.Offset(center.x, height * 0.25f)) }
        assertEquals(listOf("interrupt"), did)
        assertEquals(listOf("stop Gemini and talk"), gestures.labels)
        rule.runOnIdle { gestures.pinch() }
        settle()
        assertEquals(listOf("interrupt", "interrupt"), did)
    }

    @Test fun theCardsConfirmAndCancel() {
        show(TalkData.live.copy(card = TalkData.answer, turn = Turn.MODEL))
        assertEquals("the card leads, even while Gemini reads it back", listOf("confirm"), gestures.labels)
        rule.onNode(hasContentDescription("Proposed: Answer 2. Move to the server store")).assertExists()
        rule.onNode(hasContentDescription("Cancel")).performClick()
        rule.onNode(hasContentDescription("Confirm")).performClick()
        rule.runOnIdle { gestures.pinch() }
        settle()
        assertEquals(listOf("cancel", "confirm", "confirm"), did)
        // End steps aside for the card.
        rule.onNode(hasContentDescription("End the call")).assertDoesNotExist()
    }

    @Test fun aNewCardTakesNoConfirmUntilItHasShownAMoment() {
        show(TalkData.live.copy(turn = Turn.MODEL))
        ui = ui.copy(card = TalkData.answer)
        settle(32)
        // A touch or pinch on its way as the card rises does nothing.
        rule.onNode(hasContentDescription("Confirm")).performClick()
        rule.runOnIdle { gestures.pinch() }
        settle(32)
        assertEquals(emptyList<String>(), did)
        settle()
        rule.onNode(hasContentDescription("Confirm")).performClick()
        assertEquals(listOf("confirm"), did)
    }

    @Test fun duringTheCountdownUndoShowsAndNothingTakesThePinch() {
        show(TalkData.live.copy(card = TalkData.answer, countdown = Countdown("p1", 0, 2_000)))
        assertEquals(emptyList<String>(), gestures.labels)
        rule.onNode(hasContentDescription("Confirm")).assertIsNotEnabled()
        rule.onNode(hasContentDescription("Undo")).performClick()
        assertEquals(listOf("undo"), did)
    }

    @Test fun inAmbientNothingTakesThePinchAndTheCardsButtonsHide() {
        show(TalkData.live.copy(card = TalkData.answer, turn = Turn.MODEL))
        ambient.enter()
        settle(32)
        assertEquals(emptyList<String>(), gestures.labels)
        rule.onRoot().performTouchInput { click(center) }
        assertEquals("a dimmed screen does not interrupt", emptyList<String>(), did)
    }

    @Test fun aFailureOffersRetryOrClose() {
        show(TalkUi(TalkData.target, phase = TalkPhase.FAILED, failure = TalkFailure("Vertex AI unreachable", "timeout", retry = true)))
        rule.onNode(hasText("Try again")).performClick()
        ui = TalkUi(TalkData.target, phase = TalkPhase.FAILED, failure = TalkFailure("Set up Vertex AI in RMNG Settings", null, retry = false))
        settle()
        rule.onNode(hasText("Close")).performClick()
        assertEquals(listOf("retry", "end"), did)
        assertEquals(emptyList<String>(), gestures.labels)
    }

    // ---- the way in ----

    private var talks = 0
    private var stops = 0

    private fun session(start: SessionUi, speaking: Boolean = false) {
        rule.setContent {
            Watch {
                CompositionLocalProvider(LocalPinch provides gestures) {
                    SessionView(
                        ui = start,
                        sid = "49a5c1f2",
                        now = SessionData.NOW,
                        notice = null,
                        busy = false,
                        quickReplies = emptyList(),
                        reading = null,
                        speaking = speaking,
                        voice = VoiceUi(),
                        actions = SessionActions(talk = { talks++ }, stopReading = { stops++ }),
                    )
                }
            }
        }
        settle(1_500)
    }

    @Test fun talkSitsInReadAloudsPlace() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said))
        rule.onNode(hasContentDescription("Read aloud")).assertDoesNotExist()
        rule.onNode(hasContentDescription("Talk")).performClick()
        assertEquals(1, talks)
    }

    @Test fun whileAutoReadSpeaksTheButtonStopsIt() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said), speaking = true)
        rule.onNode(hasContentDescription("Stop reading")).performClick()
        assertEquals(1, stops)
        assertEquals(0, talks)
    }

    @Test fun aWaitingSessionOffersTalkItThroughUnderItsKeys() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.waiting))
        // One crown turn down, past the keys.
        repeat(3) {
            if (rule.onAllNodes(hasContentDescription("Talk it through")).fetchSemanticsNodes().isEmpty()) {
                rule.onNode(androidx.compose.ui.test.hasScrollAction()).performTouchInput { swipeUp(durationMillis = 300) }
                settle(1_200)
            }
        }
        rule.onNode(hasContentDescription("Talk it through")).performClick()
        assertEquals(1, talks)
    }

    @Test fun anEndedSessionOffersNoTalk() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said).onFailure(404, "gone"))
        rule.onNode(hasContentDescription("Talk")).assertIsNotEnabled()
    }
}
