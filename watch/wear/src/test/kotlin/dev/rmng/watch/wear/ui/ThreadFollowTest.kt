package dev.rmng.watch.wear.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import dev.rmng.watch.shared.ChatMessage
import dev.rmng.watch.shared.ChatRole
import dev.rmng.watch.shared.ChatSnapshot
import dev.rmng.watch.shared.Rec
import dev.rmng.watch.shared.RecKind
import dev.rmng.watch.shared.SessionEvent
import dev.rmng.watch.wear.core.ChatUi
import dev.rmng.watch.wear.core.SessionUi
import dev.rmng.watch.wear.io.Hearing
import dev.rmng.watch.wear.io.OrbRequest
import dev.rmng.watch.wear.io.Reading
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.shots.SessionData
import dev.rmng.watch.wear.shots.Watch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * A live transcript under the operator's hands: new rows never move the list while the crown
 * turns or a finger is down, and a follow keeps its speed across a burst of rows.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class ThreadFollowTest {
    @get:Rule val rule = createComposeRule()

    private var ui by mutableStateOf(SessionUi())
    private var reading by mutableStateOf<Reading?>(null)
    private var request by mutableStateOf<OrbRequest?>(null)
    private var hearing by mutableStateOf<Hearing>(Hearing.Idle)
    private var sent: String? = null
    private var run by mutableIntStateOf(0)
    private lateinit var state: TransformingLazyColumnState
    private var t = SessionData.NOW / 1000
    private var start = SessionUi()

    private fun rec(i: Int) = SessionEvent.Record(
        Rec(RecKind.ASSISTANT, ++t, "Message $i: the agent reports progress on step $i of the plan, with a sentence or two of detail."),
    )

    /** The session of SessionShots with 14 more messages, open at its end. */
    private fun open() {
        var u = SessionData.ui(SessionData.snapshot)
        for (i in 0 until 14) u = u.onEvent(rec(i))
        start = u
        ui = u
        rule.mainClock.autoAdvance = false
        rule.setContent {
            Watch {
                // A new run starts the session over, with a list of its own.
                key(run) {
                    state = rememberTransformingLazyColumnState()
                    SessionView(
                        ui, "49a5c1f2", SessionData.NOW, null, false, emptyList(), reading, false,
                        VoiceUi(request = request, hearing = hearing, closed = { request = null }),
                        SessionActions(send = { text, now ->
                            val (next, key) = ui.send(text, now)
                            ui = next
                            sent = key
                            key
                        }),
                        state = state,
                    )
                }
            }
        }
        step(1_500)
    }

    /** Starts the session over at its end, as [open] left it. */
    private fun reopen() {
        ui = start
        reading = null
        run++
        step(1_500)
    }

    /** One frame. */
    private fun frame() {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(16)
    }

    /** [ms] of frames. [each] runs after each one. */
    private fun step(ms: Long, each: () -> Unit = {}) {
        repeat((ms / 16).toInt()) {
            frame()
            each()
        }
    }

    /** One crown event of [px], positive toward the end. */
    private fun crown(px: Float) {
        rule.onNode(hasScrollToIndexAction()).performRotaryScrollInput { rotateToScrollVertically(px) }
    }

    private fun offsets(): Map<Any, Int> = state.layoutInfo.visibleItems.associate { it.key to it.offset }

    /** How far the list moved toward its end from [before] to [after], by a row both show. */
    private fun moved(before: Map<Any, Int>, after: Map<Any, Int>): Int {
        val k = before.keys.firstOrNull { it in after } ?: throw AssertionError("the list moved past every row it showed")
        return before.getValue(k) - after.getValue(k)
    }

    private val pills: Int get() = rule.onAllNodesWithText("new", substring = true).fetchSemanticsNodes().size

    /**
     * Turning forward at the end while rows arrive: the list only ever moves toward the end,
     * and it rests at the end once the crown does.
     */
    @Test fun aForwardTurnAtTheEndIsNeverPulledBack() {
        open()
        assertFalse(state.canScrollForward)
        val frames = mutableListOf(offsets())
        repeat(6) { i ->
            if (i % 2 == 1) ui = ui.onEvent(rec(100 + i))
            crown(40f)
            frame()
            frames += offsets()
        }
        step(2_000) { frames += offsets() }
        val back = frames.zipWithNext { a, b -> moved(a, b) }.filter { it < 0 }
        assertTrue("the list moved back by $back", back.isEmpty())
        assertFalse(state.canScrollForward)
    }

    /** Turning up while a row arrives: the list holds where the crown left it, and "1 new" shows. */
    @Test fun aTurnUpHoldsWhileARowArrives() {
        open()
        crown(-40f)
        frame()
        ui = ui.onEvent(rec(100))
        crown(-40f)
        frame()
        crown(-40f)
        frame()
        step(1_000)
        val rest = offsets()
        step(1_500)
        assertEquals(0, moved(rest, offsets()))
        assertTrue(state.canScrollForward)
        rule.onAllNodesWithText("1 new").fetchSemanticsNodes().let { assertEquals(1, it.size) }
    }

    /** A hard turn up, then the crown's fling: a row arriving mid-fling does not shorten it. */
    @Config(shadows = [RotaryFlingShadow::class])
    @Test fun aRowMidFlingDoesNotShortenIt() {
        open()
        fun spin(arrive: Boolean): Int {
            var travel = 0
            var prev = offsets()
            fun track() {
                val now = offsets()
                travel += moved(prev, now)
                prev = now
            }
            repeat(8) {
                crown(-90f)
                frame()
                track()
            }
            // The fling takes over from the crown's spring: the list still moves 300 ms on.
            step(300) { track() }
            val before = travel
            frame()
            track()
            assertTrue(state.isScrollInProgress && travel < before)
            if (arrive) ui = ui.onEvent(rec(200))
            step(2_500) { track() }
            return -travel
        }
        val alone = spin(arrive = false)
        reopen()
        val withRow = spin(arrive = true)
        assertTrue("moved $alone px", alone > 8 * 90)
        assertEquals(alone, withRow)
    }

    /** Scrolled up, reading aloud a row off screen does not take the list away. */
    @Test fun readingAloudLeavesAnOperatorWhereTheyRead() {
        open()
        repeat(12) {
            crown(-120f)
            frame()
        }
        step(1_000)
        val rest = offsets()
        reading = Reading(ui.rows.last().key, "Message")
        step(1_200)
        assertEquals(0, moved(rest, offsets()))
        ui = ui.onEvent(rec(300))
        step(1_200)
        assertEquals(0, moved(rest, offsets()))
        assertEquals(1, pills)
    }

    /** At the end, reading aloud a row off screen brings it into view. */
    @Test fun readingAloudAtTheEndShowsTheRow() {
        open()
        val far = ui.rows[ui.rows.size - 6].key
        assertFalse(state.layoutInfo.visibleItems.any { it.key == far })
        reading = Reading(far, "Message")
        step(1_200)
        assertTrue(state.layoutInfo.visibleItems.any { it.key == far })
    }

    /** A burst of rows at the end: one follow that never stops between its first and last frame. */
    @Test fun aBurstFollowsWithoutStalling() {
        open()
        val steps = mutableListOf<Int>()
        var prev = offsets()
        for (i in 0 until 3) {
            ui = ui.onEvent(rec(500 + i))
            step(96) {
                val now = offsets()
                steps += moved(prev, now)
                prev = now
            }
        }
        step(1_200) {
            val now = offsets()
            steps += moved(prev, now)
            prev = now
        }
        val first = steps.indexOfFirst { it != 0 }
        val last = steps.indexOfLast { it != 0 }
        assertTrue("never moved", first >= 0)
        val stalls = (first..last).filter { steps[it] == 0 }
        assertTrue("stalled at frames $stalls of $steps", stalls.isEmpty())
        assertTrue("moved back: $steps", steps.none { it < 0 })
        assertFalse(state.canScrollForward)
    }

    /** A finger resting on the list holds the follow until it lifts and the list is quiet. */
    @Test fun aFingerDownHoldsTheFollow() {
        open()
        rule.onNode(hasScrollToIndexAction()).performTouchInput { down(center) }
        ui = ui.onEvent(rec(600))
        step(1_000)
        assertTrue(state.canScrollForward)
        rule.onNode(hasScrollToIndexAction()).performTouchInput { up() }
        step(1_500)
        assertFalse(state.canScrollForward)
    }

    /** The host chat follows by the same rules: a turn up holds while a reply arrives. */
    @Test fun theHostChatHoldsUnderTheCrown() {
        fun message(i: Int) = ChatMessage("$i", if (i % 2 == 0) ChatRole.USER else ChatRole.ASSISTANT, "Message $i: a line or two about the step the host agent is on.")
        val chat = ChatSnapshot(busy = false, messages = (0 until 16).map(::message))
        var chatUi by mutableStateOf(ChatUi().onSnapshot(chat))
        rule.mainClock.autoAdvance = false
        rule.setContent {
            Watch {
                state = rememberTransformingLazyColumnState()
                HostChatView(chatUi, "Watch summary route", null, false, null, false, VoiceUi(), HostChatActions(), state = state)
            }
        }
        step(1_500)
        assertFalse(state.canScrollForward)
        repeat(3) {
            crown(-40f)
            frame()
            if (it == 0) chatUi = chatUi.onSnapshot(chat.copy(messages = chat.messages + message(17)))
        }
        step(1_000)
        val rest = offsets()
        step(1_500)
        assertEquals(0, moved(rest, offsets()))
        assertEquals(1, rule.onAllNodesWithText("1 new").fetchSemanticsNodes().size)
    }

    /**
     * A crown can send a small opposite delta as a turn stops: a nudge that small toward the top
     * keeps the thread following.
     */
    @Test fun aSmallNudgeUpKeepsFollowing() {
        open()
        crown(-4f)
        frame()
        step(1_000)
        assertTrue(state.canScrollForward)
        ui = ui.onEvent(rec(700))
        step(1_500)
        assertFalse(state.canScrollForward)
        assertEquals(0, pills)
    }

    /**
     * A spoken message too tall to show whole, sent while the operator reads a little way up:
     * the list glides to the bubble's top and stays there, its first lines in view.
     */
    @Config(qualifiers = Screens.SMALL)
    @Test fun aTallSendFromUpTheThreadKeepsItsTop() {
        open()
        // Up the thread by less than its last row, which still shows: the new bubble lands
        // below the screen.
        crown(-300f)
        step(1_000)
        assertTrue(state.canScrollForward)
        val words = List(40) { "part $it of a long dictated message about the redirect fix" }.joinToString(", ")
        request = OrbRequest(false, null)
        hearing = Hearing.Heard(words)
        step(2_000)
        val info = state.layoutInfo
        val bubble = info.visibleItems.single { it.key == sent }
        val inset = with(rule.density) { 10.dp.roundToPx() }
        assertTrue("the bubble is too tall to show whole: ${bubble.measuredHeight}", bubble.measuredHeight > info.viewportSize.height - info.beforeContentPadding - info.afterContentPadding)
        assertEquals("the bubble's top rests at the top", info.beforeContentPadding.toFloat(), (bubble.offset + inset).toFloat(), 2f)
        assertTrue(state.canScrollForward)
    }
}
