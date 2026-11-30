package dev.rmng.watch.wear.ui

import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.Rec
import dev.rmng.watch.shared.RecKind
import dev.rmng.watch.shared.SessionDetail
import dev.rmng.watch.shared.SessionEvent
import dev.rmng.watch.wear.core.CrownPull
import dev.rmng.watch.wear.core.SessionUi
import dev.rmng.watch.wear.io.Haptics
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.shots.SessionData
import dev.rmng.watch.wear.shots.Watch
import dev.rmng.watch.wear.ui.motion.ContainerTransformScope
import dev.rmng.watch.wear.ui.motion.HapticChoreographer
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.MotionSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.math.abs

/**
 * The session deck in WearNav's sessions destination, with SessionView fixtures for each
 * session and no network: an open session moves to its neighbors in the list.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class SessionDeckTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var list: TransformingLazyColumnState
    private lateinit var deck: SessionDeck
    private val states = HashMap<String, TransformingLazyColumnState>()
    private val composed = LinkedHashSet<String>()
    private val seeds = HashMap<String, AgentSession?>()
    /** The transform each session's slot got last. */
    private val transforms = HashMap<String, ContainerTransformScope?>()
    private val warmed = mutableListOf<String>()
    private val uis = mutableStateMapOf<String, SessionUi>()
    /** The chrome each session's slot got last. */
    private val chromes = HashMap<String, ThreadChrome>()
    /** The controls pressed, as "<session> <control>". */
    private val pressed = mutableListOf<String>()
    private var motionNow by mutableStateOf(MotionSpec.Full)
    private var switches = 0
    private var clicks = 0

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    private fun session(name: String) = SessionData.busy.copy(id = name, title = "Session $name", lastSaid = null)

    /** A transcript long enough to scroll, whose rows name their session. */
    private fun transcript(s: AgentSession): SessionUi {
        val t0 = SessionData.NOW / 1000 - 600
        val rows = (0 until 14).map { i ->
            Rec(RecKind.ASSISTANT, t0 + i, "${s.id} $i: the agent reports progress on step $i of the plan, with a sentence or two of detail.")
        }
        return SessionUi().onEvent(SessionEvent.Snapshot(SessionDetail(s, SessionData.records + rows)))
    }

    /** The destination over [sessions], settled with its cards in place. */
    private fun open(sessions: List<AgentSession>, motion: MotionSpec = MotionSpec.Full) {
        sessions.forEach { uis[it.id] = transcript(it) }
        motionNow = motion
        // Haptics(enabled) asks the setting once per haptic it plays.
        val haptics = HapticChoreographer(Haptics(ApplicationProvider.getApplicationContext()) { clicks++; false })
        rule.setContent {
            Watch {
                CompositionLocalProvider(LocalHaptics provides haptics, LocalMotion provides motionNow) {
                    list = rememberTransformingLazyColumnState()
                    SessionsDestination(
                        ui = SessionsUi(sessions),
                        title = "we-142",
                        onSwitch = { switches++ },
                        listState = list,
                        prefetch = { s -> DisposableEffect(s.id) { warmed += s.id; onDispose {} } },
                    ) { slot ->
                        val state = rememberTransformingLazyColumnState()
                        states[slot.sid] = state
                        seeds[slot.sid] = slot.seed
                        transforms[slot.sid] = slot.transform
                        deck = slot.deck
                        DisposableEffect(slot.sid) {
                            composed += slot.sid
                            onDispose { composed -= slot.sid }
                        }
                        val ui = uis.getValue(slot.sid)
                        // As SessionScreen keeps it.
                        val chrome = rememberThreadChrome(played = ui.fresh)
                        chromes[slot.sid] = chrome
                        SessionView(
                            ui, slot.sid, SessionData.NOW, null, false, emptyList(), null, false,
                            VoiceUi(speak = { _, _ -> pressed += "${slot.sid} speak" }),
                            SessionActions(
                                send = { _, _ -> pressed += "${slot.sid} send"; null },
                                key = { pressed += "${slot.sid} key $it" },
                                readAloud = { pressed += "${slot.sid} read" },
                            ),
                            chrome = chrome,
                            transform = slot.transform,
                            state = state,
                            deck = slot.deck,
                        )
                    }
                }
            }
        }
        step(1_500)
    }

    private fun tap(name: String) {
        rule.onNode(hasText("Session $name") and hasClickAction()).performClick()
        step(1_000)
        // The card's press clicks.
        clicks = 0
    }

    /** [ms] of 16 ms frames. */
    private fun step(ms: Long) {
        repeat((ms / 16).toInt()) {
            Snapshot.sendApplyNotifications()
            rule.mainClock.advanceTimeBy(16)
        }
    }

    /** One crown event of [px], positive toward the end, then the crown's glide. */
    private fun crown(px: Float) {
        rule.onRoot().performRotaryScrollInput { rotateToScrollVertically(px) }
        step(2_000)
    }

    /**
     * A turn of [events] crown events of [px], one per frame (events sent together would
     * collapse into one). [each] runs after each frame.
     */
    private fun turn(events: Int, px: Float, each: () -> Unit = {}) {
        repeat(events) {
            rule.onRoot().performRotaryScrollInput { rotateToScrollVertically(px) }
            step(16)
            each()
        }
    }

    private fun action(label: String) = SemanticsMatcher("has the action \"$label\"") { node ->
        node.config.getOrNull(SemanticsActions.CustomActions)?.any { it.label == label } == true
    }

    private fun TransformingLazyColumnState.offsets(): Map<Any, Int> = layoutInfo.visibleItems.associate { it.key to it.offset }

    @Test fun theNextSessionActionMovesTheDeckAndTheCrownTurnsTheNewList() {
        val sessions = ('A'..'E').map { session("$it") }
        val (b, c) = sessions[1] to sessions[2]
        // D and E give the list room to center C: it pins its last card to the bottom.
        open(sessions)
        tap("B")
        assertEquals(setOf("B"), composed)
        assertEquals(b, seeds["B"])

        perform(NEXT_SESSION)
        step(500)
        assertEquals(setOf("C"), composed)
        assertEquals(c, seeds["C"])
        assertEquals(1, switches)
        assertEquals(listOf(PREVIOUS_SESSION, NEXT_SESSION), actions(NEXT_SESSION))

        val cBefore = states.getValue("C").offsets()
        val bBefore = states.getValue("B").offsets()
        val listBefore = list.offsets()
        crown(-80f)
        assertNotEquals("C's list holds still under the crown", cBefore, states.getValue("C").offsets())
        assertEquals(bBefore, states.getValue("B").offsets())
        assertEquals(listBefore, list.offsets())
        // The list behind the session centers C's card, so back returns to it.
        assertEquals("s:C", middleKey(list))

        // The last session offers only the way back.
        perform(NEXT_SESSION)
        step(200)
        perform(NEXT_SESSION)
        step(200)
        assertEquals(setOf("E"), composed)
        assertEquals(listOf(PREVIOUS_SESSION), actions(PREVIOUS_SESSION))
        assertEquals(3, switches)
    }

    /** Runs the custom action [label] as an accessibility service would. */
    private fun perform(label: String) {
        val node = rule.onNode(action(label)).fetchSemanticsNode()
        assertTrue(node.config[SemanticsActions.CustomActions].single { it.label == label }.action())
    }

    /** The labels of every custom action on the node that has [label]. */
    private fun actions(label: String): List<String> =
        rule.onNode(action(label)).fetchSemanticsNode().config[SemanticsActions.CustomActions].map { it.label }

    /** A card first laid out while the session covers the list skips its rise: it is in place when the list shows. */
    @Test fun aCardLaidOutUnderTheSessionIsAlreadyInPlace() {
        val sessions = ('A'..'J').map { session("$it") }
        open(sessions)
        tap("A")
        repeat(7) {
            perform(NEXT_SESSION)
            step(16)
        }
        step(32)
        val card = rule.onNode(hasText("Session H") and hasClickAction())
        val first = card.fetchSemanticsNode().boundsInRoot
        step(1_500)
        assertEquals(first, card.fetchSemanticsNode().boundsInRoot)
        assertEquals("s:H", middleKey(list))
        assertEquals(setOf("H"), composed)
    }

    /** A crown push against the end loads the next session ahead of a switch, and the top the previous one. */
    @Test fun aPushAgainstAnEndWarmsThatNeighbor() {
        open(listOf(session("A"), session("B"), session("C")))
        tap("B")
        // B opens at its end: a forward turn pushes against it.
        crown(40f)
        assertEquals(listOf("C"), warmed)
        perform(PREVIOUS_SESSION)
        step(500)
        assertEquals(setOf("A"), composed)
        // The first session offers only the way on.
        assertEquals(listOf(NEXT_SESSION), actions(NEXT_SESSION))
        // A opens at its end too: a turn up moves its list and loads nothing.
        crown(-40f)
        assertEquals(listOf("C"), warmed)
        assertTrue(states.getValue("A").canScrollBackward)
    }

    /**
     * A turn that runs into the end only shows the way. A stop at the end, then a turn past
     * 64 dp, switches to the next session with one click.
     */
    @Test fun aStopAtTheEndThenATurnSwitches() {
        open(listOf(session("A"), session("B"), session("C")))
        tap("B")
        // B opens at its end: scroll it up, then run back into the end in one gesture.
        crown(-300f)
        assertTrue(states.getValue("B").canScrollForward)
        var most = 0f
        turn(12, 50f) { most = maxOf(most, deck.pullOf("B")) }
        step(1_000)
        assertEquals(setOf("B"), composed)
        assertEquals(0, clicks)
        assertTrue("the peek shows the way, at most a third: $most", most > 0.1f && most <= CrownPull.UNARMED_CAP)
        assertEquals("the pull springs back", 0f, deck.pullOf("B"))
        assertFalse(states.getValue("B").canScrollForward)
        assertTrue(warmed.isEmpty())

        // 240 px against the 128 px commit at xhdpi. The transcript lifts off its end as the
        // pull grows, then C grows out of the peek card.
        val row = rule.onNode(hasText("B 13", substring = true))
        val rest = row.fetchSemanticsNode().boundsInRoot.top
        var lifted = 0f
        var grew: ContainerTransformScope? = null
        turn(6, 40f) {
            if ("C" !in composed) lifted = maxOf(lifted, rest - row.fetchSemanticsNode().boundsInRoot.top)
            else if (grew == null) grew = transforms["C"]
        }
        assertTrue("the transcript lifts by $lifted px", lifted > 10f)
        assertEquals(listOf("C"), warmed)
        val launch = grew?.launch
        assertEquals("C", launch?.key)
        assertTrue(grew!!.moving)
        // The peek's card and the parts that fly into C's status line and title.
        assertEquals(setOf("agent", "status", "title"), launch?.shared?.keys)
        step(500)
        assertEquals(setOf("C"), composed)
        assertEquals(1, clicks)
        assertEquals(1, switches)
        assertNull(deck.growing)
        // Grown, C has the overlay's own transform: the tapped card's.
        assertEquals("B", transforms.getValue("C")?.launch?.key)
    }

    /** One long spin moves one session: the deck takes the rest of it, and the new session's list holds still. */
    @Test fun aLongSpinSwitchesOnce() {
        open(('A'..'D').map { session("$it") })
        tap("B")
        turn(40, 30f)
        // The same gesture turns back.
        turn(10, -30f)
        step(2_000)
        assertEquals(setOf("C"), composed)
        assertEquals(1, clicks)
        assertEquals(1, switches)
        assertFalse(states.getValue("C").canScrollForward)
        assertEquals(0f, deck.pullOf("C"))
        // The next gesture is C's own.
        crown(-60f)
        assertTrue(states.getValue("C").canScrollForward)
    }

    /** Turns the crown on toward the end of B until the deck switches to C. */
    private fun pullToNext() {
        var events = 0
        while ("C" !in composed) {
            turn(1, 40f)
            check(++events < 20) { "no switch" }
        }
    }

    /**
     * A turn that starts while the switch still grows is the new session's once the grow ends:
     * the deck holds only the gesture that made the switch.
     */
    @Test fun aTurnThatStartsDuringTheGrowTurnsTheNewSession() {
        open(listOf(session("A"), session("B"), session("C")))
        tap("B")
        pullToNext()
        // A stop longer than a gesture's gap, with C still growing.
        step(240)
        assertTrue(deck.leaving != null)
        val before = states.getValue("C").offsets()
        turn(60, -20f)
        assertNull(deck.leaving)
        assertNotEquals("C's list holds still under the crown", before, states.getValue("C").offsets())
        assertEquals(setOf("C"), composed)
        assertEquals(1, clicks)
        assertEquals(1, switches)
    }

    /** A tap while C grows out of the peek card never reaches B's controls, which show around the card. */
    @Test fun aTapDuringAGrowNeverReachesTheSessionLeft() {
        open(listOf(session("A"), session("B"), session("C")))
        tap("B")
        val read = rule.onNode(hasContentDescription("Read aloud")).fetchSemanticsNode().boundsInRoot.center
        pullToNext()
        assertTrue(deck.growing != null)
        rule.onRoot().performTouchInput { click(read) }
        step(16)
        assertEquals(emptyList<String>(), pressed)
    }

    /** The screen dims while a pull springs back: the pull still goes back to rest. */
    @Test fun aPullSpringingBackRestsWhenTheScreenDims() {
        open(listOf(session("A"), session("B"), session("C")))
        tap("B")
        // B opens at its end: scroll it up, then run back into the end in one gesture.
        crown(-300f)
        turn(12, 50f)
        // The crown's glide ends: the pull holds, waiting to spring back.
        var shown = deck.pullOf("B")
        var still = 0
        while (still < 2) {
            step(16)
            val now = deck.pullOf("B")
            if (now == shown) still++ else still = 0
            shown = now
        }
        assertTrue(shown > 0f)
        motionNow = MotionSpec.Ambient
        step(1_000)
        assertEquals(0f, deck.pullOf("B"))
        assertEquals(setOf("B"), composed)
    }

    /** A live message types out once: when the deck comes back to its session, it shows whole. */
    @Test fun aSessionComeBackToKeepsItsArrivalsPlayed() {
        open(('A'..'C').map { session("$it") })
        tap("B")
        val said = Rec(RecKind.ASSISTANT, SessionData.NOW / 1000 + 60, "A live message types out once, the first time it shows, and never again.")
        uis["B"] = uis.getValue("B").onEvent(SessionEvent.Record(said))
        val key = uis.getValue("B").fresh.single()
        step(3_000)
        assertFalse("the message typed out", chromes.getValue("B").arrivals.types(key, fresh = true))
        perform(NEXT_SESSION)
        step(500)
        perform(PREVIOUS_SESSION)
        step(16)
        assertFalse("the message types again", chromes.getValue("B").arrivals.types(key, fresh = true))
    }

    /** The last session has nothing after it: a turn past its end pulls nothing and clicks nothing. */
    @Test fun theLastSessionTurnsPastItsEndAlone() {
        open(listOf(session("A"), session("B"), session("C")))
        tap("C")
        var most = 0f
        turn(20, 40f) { most = maxOf(most, abs(deck.pullOf("C"))) }
        step(1_000)
        assertEquals(setOf("C"), composed)
        assertEquals(0, clicks)
        assertEquals(0f, most)
    }

    /** A record that lands mid-pull moves the end: the pull drops, and the rest of the turn cannot switch. */
    @Test fun aRecordMidPullSwitchesNothing() {
        open(listOf(session("A"), session("B"), session("C")))
        tap("B")
        var pushed = false
        turn(30, 20f) {
            if (!pushed && deck.pullOf("B") >= 0.5f) {
                pushed = true
                val rec = Rec(RecKind.ASSISTANT, SessionData.NOW / 1000 + 60, "A new record lands in the middle of the pull, with enough words for two lines.")
                uis["B"] = uis.getValue("B").onEvent(SessionEvent.Record(rec))
            }
        }
        step(1_000)
        assertTrue(pushed)
        assertEquals(setOf("B"), composed)
        assertEquals(0, clicks)
        assertEquals(0, switches)
    }

    /** A touch swipe past the end keeps the list's own stretch, even after the crown armed the end. */
    @Test fun aTouchSwipePastTheEndSwitchesNothing() {
        open(listOf(session("A"), session("B"), session("C")))
        tap("B")
        crown(10f)
        assertEquals(listOf("C"), warmed)
        // From the middle of the transcript, clear of Speak.
        rule.onRoot().performTouchInput { swipe(center, Offset(centerX, top + 10f), durationMillis = 200) }
        step(1_000)
        assertEquals(setOf("B"), composed)
        assertEquals(0, clicks)
        assertEquals(0f, deck.pullOf("B"))
    }

    /** A predictive back gesture, dragged and released. Returns the ms from the release until the session is gone. */
    private fun back(): Long {
        val back = rule.activity.onBackPressedDispatcher
        back.dispatchOnBackStarted(BackEventCompat(0f, 200f, 0f, BackEventCompat.EDGE_LEFT))
        step(48)
        back.dispatchOnBackProgressed(BackEventCompat(60f, 200f, 0.3f, BackEventCompat.EDGE_LEFT))
        step(48)
        back.onBackPressed()
        var ms = 0L
        while (composed.isNotEmpty()) {
            step(16)
            ms += 16
            check(ms < 2_000) { "the session never closed" }
        }
        return ms
    }

    /**
     * Back after the deck moved shrinks into the card of the session shown, where the list
     * centered it: the bounds the close aims at are the ones a tap on that card records.
     */
    @Test fun backAfterAFlowClosesIntoTheShownCard() {
        open(('A'..'E').map { session("$it") })
        tap("B")
        perform(NEXT_SESSION)
        step(500)
        val ms = back()
        val closedInto = transforms.getValue("C")?.launch
        assertEquals("C", closedInto?.key)
        assertTrue("shrank into the card in $ms ms", ms > Motion.SHORT_MS + 48)
        step(500)
        tap("C")
        assertEquals(transforms.getValue("C")?.launch?.bounds, closedInto?.bounds)
        assertEquals(listOf(PREVIOUS_SESSION, NEXT_SESSION), actions(NEXT_SESSION))
    }

    /**
     * Back after moving away and back again aims at the re-centered card, not where it stood at
     * the tap. B, not A: the list cannot center its first card, which stays where it was tapped.
     */
    @Test fun backAfterFlowingBackClosesIntoTheRecenteredCard() {
        open(('A'..'E').map { session("$it") })
        tap("B")
        val tapped = transforms.getValue("B")?.launch?.bounds
        perform(NEXT_SESSION)
        step(500)
        perform(PREVIOUS_SESSION)
        step(500)
        back()
        val closedInto = transforms.getValue("B")?.launch
        assertEquals("B", closedInto?.key)
        assertNotEquals(tapped, closedInto?.bounds)
        step(500)
        tap("B")
        assertEquals(transforms.getValue("B")?.launch?.bounds, closedInto?.bounds)
    }

    /** Back while a switch grows ends the switch at once and closes the session it grew. */
    @Test fun backDuringAGrowClosesTheNewSession() {
        open(listOf(session("A"), session("B"), session("C")))
        tap("B")
        turn(6, 40f)
        assertTrue(deck.growing != null)
        assertEquals(setOf("B", "C"), composed)
        val back = rule.activity.onBackPressedDispatcher
        back.dispatchOnBackStarted(BackEventCompat(0f, 200f, 0f, BackEventCompat.EDGE_LEFT))
        step(16)
        assertNull(deck.growing)
        assertEquals(setOf("C"), composed)
        assertEquals("C", transforms.getValue("C")?.launch?.key)
        back.onBackPressed()
        step(1_000)
        assertTrue(composed.isEmpty())
    }

    /**
     * With reduced motion the transcript holds still under a pull, and a switch is a straight
     * [Motion.MICRO_MS] crossfade. It starts on the frame after the commit and lands on the first
     * frame at or past its end: 144 ms after the commit at 16 ms frames.
     */
    @Test fun reducedMotionCrossfadesTheSwitch() {
        open(listOf(session("A"), session("B"), session("C")), MotionSpec.Reduced)
        tap("B")
        val row = rule.onNode(hasText("B 13", substring = true))
        val rest = row.fetchSemanticsNode().boundsInRoot
        // B opens at its end: a stop there, then a turn on, pulls without a lift.
        turn(2, 20f)
        assertTrue(deck.pullOf("B") > 0f)
        assertEquals(rest, row.fetchSemanticsNode().boundsInRoot)
        var events = 0
        while ("C" !in composed) {
            turn(1, 40f)
            check(++events < 20) { "no switch" }
        }
        assertNull(deck.growing)
        assertEquals(1, clicks)
        var ms = 0L
        while (deck.fade < 1f) {
            step(16)
            ms += 16
            check(ms < 1_000) { "the crossfade never ended" }
        }
        // Bounded both ways: a switch that cut straight to C would end the loop at once.
        assertTrue("faded in $ms ms", ms >= Motion.MICRO_MS && ms <= Motion.MICRO_MS + 32)
        // B leaves on the next frame.
        step(16)
        assertEquals(setOf("C"), composed)
    }

    /** Back with no move shrinks into the tapped card, which takes longer than the fade. */
    @Test fun backWithoutAMoveShrinksIntoTheCard() {
        open(('A'..'E').map { session("$it") })
        tap("B")
        val ms = back()
        assertTrue("closed in $ms ms", ms > Motion.SHORT_MS + 48)
    }
}
