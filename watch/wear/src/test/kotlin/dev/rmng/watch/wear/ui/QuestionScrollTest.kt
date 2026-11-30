package dev.rmng.watch.wear.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import dev.rmng.watch.shared.Rec
import dev.rmng.watch.shared.RecKind
import dev.rmng.watch.shared.SessionDetail
import dev.rmng.watch.shared.SessionEvent
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.wear.core.Line
import dev.rmng.watch.wear.core.SessionUi
import dev.rmng.watch.wear.io.Reading
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.shots.SessionData
import dev.rmng.watch.wear.shots.Watch
import dev.rmng.watch.wear.ui.motion.ExpandOrigin
import dev.rmng.watch.wear.ui.motion.ExpandingOverlay
import dev.rmng.watch.wear.ui.motion.LocalExpandOrigin
import dev.rmng.watch.wear.ui.motion.collectAsHeldState
import dev.rmng.watch.wear.ui.motion.coveredBy
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * A waiting session's question scrolls to the top of the screen, under the status line, with
 * its first option below: when the session opens, and when the question arrives in an open one,
 * also on an ambient tick.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class QuestionScrollTest {
    @get:Rule val rule = createComposeRule()

    private var ui by mutableStateOf(SessionUi())
    private var reading by mutableStateOf<Reading?>(null)
    private lateinit var state: TransformingLazyColumnState
    private var t = SessionData.NOW / 1000

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    private fun frame() {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(16)
    }

    private fun step(ms: Long) = repeat((ms / 16).toInt()) { frame() }

    private fun rec(text: String) = SessionEvent.Record(Rec(RecKind.ASSISTANT, ++t, text))

    /** The session view of [ui], with [replies] as its quick replies. */
    private fun session(replies: List<String> = emptyList()) {
        rule.setContent {
            Watch {
                state = rememberTransformingLazyColumnState()
                SessionView(ui, "49a5c1f2", SessionData.NOW, null, false, replies, reading, false, VoiceUi(), SessionActions(), state = state)
            }
        }
        step(1_500)
    }

    /** The ask item's top, in px from the top of the screen. Fails when it is not on screen. */
    private fun askOffset(): Int =
        state.layoutInfo.visibleItems.firstOrNull { it.key == "ask" }?.offset ?: throw AssertionError("the question is off screen")

    /** Where the ask item's top rests: the record gap over the question's place under the status line. */
    private fun askTop(): Int = with(rule.density) { askTop((state.layoutInfo.viewportSize.height / density).dp) }

    /**
     * A waiting session opened from its card in the sessions list: the session composes in a
     * frame whose layout has already run, so the question's scroll starts before the thread's
     * first jump to its end.
     */
    @Test fun aWaitingSessionOpenedFromItsCardShowsItsQuestion() {
        ui = SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.waiting)
        var open by mutableStateOf<String?>(null)
        rule.setContent {
            Watch {
                val origin = remember { ExpandOrigin() }
                CompositionLocalProvider(LocalExpandOrigin provides origin) {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize().coveredBy(origin))
                        open?.let { sid ->
                            key(sid) {
                                ExpandingOverlay(sid, onClosed = { open = null }) { tr ->
                                    state = rememberTransformingLazyColumnState()
                                    SessionView(ui, sid, SessionData.NOW, null, false, emptyList(), null, false, VoiceUi(), SessionActions(), transform = tr, state = state)
                                }
                            }
                        }
                    }
                }
            }
        }
        step(500)
        open = "asks"
        step(1_500)
        assertEquals(askTop(), askOffset())
    }

    /** The same session composed straight away, as a deep link opens it. */
    @Test fun aWaitingSessionShowsItsQuestion() {
        ui = SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.waiting)
        session()
        assertEquals(askTop(), askOffset())
    }

    /** An idle session with its quick replies asks: the chips leave the end of the thread as the question arrives. */
    @Test fun aQuestionThatReplacesTheChipsScrollsToTheTop() {
        ui = SessionData.ui(SessionData.snapshot, SessionData.said).onEvent(SessionEvent.Session(SessionData.busy.copy(status = SessionStatus.IDLE)))
        session(replies = listOf("continue", "yes, go ahead"))
        ui = ui.onEvent(SessionData.waiting)
        step(1_500)
        assertEquals(askTop(), askOffset())
    }

    /** A record lands just after the question: the question keeps its place at the top. */
    @Test fun aRowJustAfterTheQuestionLeavesItAtTheTop() {
        ui = SessionData.ui(SessionData.snapshot, SessionData.said)
        session()
        ui = ui.onEvent(SessionData.waiting)
        frame()
        frame()
        ui = ui.onEvent(rec("Asking which store to use before the redirect fix goes further."))
        step(1_500)
        assertEquals(askTop(), askOffset())
    }

    /**
     * Opened from its card, a waiting session shows the card's question before its transcript
     * loads. The question keeps its place at the top once the rows arrive.
     */
    @Test fun aSeededQuestionKeepsItsPlaceWhenTheRowsLoad() {
        val waiting = SessionData.waiting.session
        ui = SessionUi.seeded(waiting)
        session()
        ui = ui.onEvent(SessionEvent.Snapshot(SessionDetail(waiting, SessionData.records)))
        step(1_500)
        assertEquals(askTop(), askOffset())
    }

    /**
     * The wrist is down: the transcript changes on the ambient tick only, as SessionScreen holds
     * it. A question that arrives on a tick goes to the top at once, and a record on the next
     * tick, which the thread follows by a jump in ambient, leaves it there. So does the wake.
     */
    @Test fun aQuestionOnAnAmbientTickGoesToTheTopAndStays() {
        val ambient = FakeAmbientModeManager()
        val stream = MutableStateFlow(SessionData.ui(SessionData.snapshot, SessionData.said))
        rule.setContent {
            Watch(ambient) {
                state = rememberTransformingLazyColumnState()
                val held by stream.collectAsHeldState()
                SessionView(held, "49a5c1f2", SessionData.NOW, null, false, emptyList(), null, false, VoiceUi(), SessionActions(), state = state)
            }
        }
        step(1_500)
        ambient.enter()
        step(1_000)
        stream.value = stream.value.onEvent(SessionData.waiting)
        step(5_000)
        assertFalse("the question waits for the tick", state.layoutInfo.visibleItems.any { it.key == "ask" })
        ambient.tick()
        step(200)
        assertEquals(askTop(), askOffset())
        stream.value = stream.value.onEvent(rec("Asking which store to use before the redirect fix goes further."))
        ambient.tick()
        step(200)
        assertEquals(askTop(), askOffset())
        ambient.exit()
        step(1_000)
        assertEquals(askTop(), askOffset())
    }

    /**
     * Opened from its card while the screen is lit, a waiting session shows the card's question,
     * and the wrist drops before its transcript loads. The rows land on a tick, and the question
     * goes to the top in that frame, with no spring on the dimmed screen.
     */
    @Test fun aSeededQuestionLandsInOneFrameOnTheTick() {
        val ambient = FakeAmbientModeManager()
        val waiting = SessionData.waiting.session
        val stream = MutableStateFlow(SessionUi.seeded(waiting))
        rule.setContent {
            Watch(ambient) {
                state = rememberTransformingLazyColumnState()
                val held by stream.collectAsHeldState()
                SessionView(held, "49a5c1f2", SessionData.NOW, null, false, emptyList(), null, false, VoiceUi(), SessionActions(), state = state)
            }
        }
        step(1_500)
        ambient.enter()
        step(1_000)
        stream.value = stream.value.onEvent(SessionEvent.Snapshot(SessionDetail(waiting, SessionData.records)))
        step(1_000)
        ambient.tick()
        step(64)
        assertEquals(askTop(), askOffset())
        assertFalse("the question springs on the dimmed screen", rule.hasPendingWork())
    }

    /** Reading aloud a message off screen leaves the question at the top. */
    @Test fun readingAloudLeavesTheQuestionAtTheTop() {
        ui = SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.waiting)
        session()
        val first = ui.rows.first { it is Line.Said }.key
        assertFalse(state.layoutInfo.visibleItems.any { it.key == first })
        reading = Reading(first, "Adding the route")
        step(1_200)
        assertEquals(askTop(), askOffset())
    }
}
