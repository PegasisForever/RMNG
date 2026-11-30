package dev.rmng.watch.wear.shots

import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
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
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.SendVia
import dev.rmng.watch.shared.SessionDetail
import dev.rmng.watch.shared.SessionEvent
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.wear.core.SessionUi
import dev.rmng.watch.wear.ui.SessionActions
import dev.rmng.watch.wear.ui.SessionDeck
import dev.rmng.watch.wear.ui.SessionView
import dev.rmng.watch.wear.ui.SessionsDestination
import dev.rmng.watch.wear.ui.SessionsUi
import dev.rmng.watch.wear.ui.SessionsView
import dev.rmng.watch.wear.ui.VoiceUi
import dev.rmng.watch.wear.ui.motion.ExpandOrigin
import dev.rmng.watch.wear.ui.motion.ExpandingOverlay
import dev.rmng.watch.wear.ui.motion.LocalExpandOrigin
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.MotionSpec
import dev.rmng.watch.wear.ui.motion.coveredBy
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt

/** The flows between screens: a session grown from its card, a quick reply flying in. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class SessionFlowShots {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    @Test fun openFromCard() {
        val ui = SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.bash)
        rule.setContent {
            Watch {
                val origin = remember { ExpandOrigin() }
                var open by remember { mutableStateOf<String?>(null) }
                CompositionLocalProvider(LocalExpandOrigin provides origin) {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize().coveredBy(origin)) {
                            SessionsView(SessionsUi(listOf(SessionData.busy)), "we-161", SessionData.NOW, onSession = { open = it })
                        }
                        open?.let { sid ->
                            key(sid) {
                                ExpandingOverlay(sid, onClosed = { open = null }) { t ->
                                    SessionView(ui, sid, SessionData.NOW, null, false, emptyList(), null, false, VoiceUi(), SessionActions(), transform = t)
                                }
                            }
                        }
                    }
                }
            }
        }
        rule.mainClock.advanceTimeBy(1200)
        rule.onNode(hasText("Watch summary route") and hasClickAction(), useUnmergedTree = false).performClick()
        rule.frames("session-open", 16, 64, 128, 200, 280, 380, 520, 800)
    }

    /**
     * Sessions from a clone with one waiting session: the list rises in, then the waiting card
     * opens itself, grown from where it stands.
     */
    @Test fun opensTheWaitingSession() {
        val waiting = SessionData.waiting.session
        val ui = SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.waiting)
        val list = SessionsUi(listOf(SessionData.busy.copy(id = "other", title = "Watch summary route"), waiting.copy(id = "asks")))
        rule.setContent {
            Watch {
                val origin = remember { ExpandOrigin() }
                var open by remember { mutableStateOf<String?>(null) }
                var auto by remember { mutableStateOf<String?>("asks") }
                CompositionLocalProvider(LocalExpandOrigin provides origin) {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize().coveredBy(origin)) {
                            SessionsView(list, "we-142", SessionData.NOW, onSession = { auto = null; open = it }, autoOpen = auto)
                        }
                        open?.let { sid ->
                            key(sid) {
                                ExpandingOverlay(sid, onClosed = { open = null }) { t ->
                                    SessionView(ui, sid, SessionData.NOW, null, false, emptyList(), null, false, VoiceUi(), SessionActions(), transform = t)
                                }
                            }
                        }
                    }
                }
            }
        }
        rule.frames("sessions-autoopen", 200, 500, 640, 800, 1100)
    }

    private lateinit var deck: SessionDeck

    /**
     * The sessions of [sessions] with [shown] opened from its card, its transcript [ui], settled.
     * Another session the deck moves to shows its transcript in [others], else an empty one.
     */
    private fun deckOn(
        sessions: List<AgentSession>,
        shown: AgentSession,
        ui: SessionUi,
        others: Map<String, SessionUi> = emptyMap(),
        motion: MotionSpec = MotionSpec.Full,
    ) {
        rule.setContent {
            Watch {
                CompositionLocalProvider(LocalMotion provides motion) {
                    SessionsDestination(SessionsUi(sessions), "we-161") { slot ->
                        deck = slot.deck
                        SessionView(
                            if (slot.sid == shown.id) ui else others[slot.sid] ?: SessionUi(), slot.sid, SessionData.NOW, null, false, emptyList(), null, false, VoiceUi(), SessionActions(),
                            transform = slot.transform,
                            deck = slot.deck,
                        )
                    }
                }
            }
        }
        rule.mainClock.advanceTimeBy(1_500)
        rule.onNode(hasText(shown.displayTitle) and hasClickAction()).performClick()
        rule.mainClock.advanceTimeBy(1_500)
    }

    /** Captures `<prefix>-<percent>.png` with the crown's pull held at each of [progress]. */
    private fun pulls(prefix: String, toNext: Boolean, vararg progress: Float) {
        for (p in progress) {
            deck.showPull(toNext, p)
            // The peek composes on the first frame and draws on the next.
            Snapshot.sendApplyNotifications()
            rule.mainClock.advanceTimeBy(32)
            rule.shot("$prefix-${(p * 100).roundToInt()}")
        }
    }

    /** Busy B between idle A and waiting C, two more after: the peek gives the place, "3 of 5". */
    private val five = listOf(
        SessionData.busy.copy(id = "a", agent = Agent.CODEX, title = "Ledger tail for workflows", status = SessionStatus.IDLE, since = SessionData.NOW - 20 * 60_000),
        SessionData.busy,
        SessionData.busy.copy(id = "c", title = "Fix login redirect", status = SessionStatus.WAITING, waitingFor = "input needed"),
        SessionData.busy.copy(id = "d", title = "Usage reset banner", status = SessionStatus.IDLE),
        SessionData.busy.copy(id = "e", title = "Tile previews", status = SessionStatus.IDLE),
    )

    private val busyUi = SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.bash)

    /** At the newest message, the crown pulls on: the next session's card rises over Speak as its ring fills. */
    @Test fun pullNext() {
        deckOn(five, SessionData.busy, busyUi)
        pulls("session-pull-next", toNext = true, 0.25f, 0.6f, 1f)
    }

    /** At the title, the crown pulls back: the previous session's card drops in under the status line. */
    @Test fun pullPrevious() {
        deckOn(five, SessionData.busy, busyUi)
        toTheTop()
        pulls("session-pull-previous", toNext = false, 0.25f, 0.6f, 1f)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun pullSmall() {
        deckOn(five, SessionData.busy, busyUi)
        pulls("session-small-pull-next", toNext = true, 0.25f, 0.6f, 1f)
        toTheTop()
        pulls("session-small-pull-previous", toNext = false, 0.25f, 0.6f, 1f)
    }

    /** A waiting session and one more, busy for 4 minutes. */
    private val pair = listOf(SessionData.waiting.session, SessionData.busy.copy(id = "c", title = "Session transcript view"))

    private val waitingUi = SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.waiting)

    /**
     * A waiting session opens at its question. Turned down to its end, the list ends over Esc,
     * and so does the peek. With two sessions it names the state.
     */
    @Test fun pullWaiting() {
        deckOn(pair, pair[0], waitingUi)
        toTheEnd()
        pulls("session-pull-waiting", toNext = true, 0.6f)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun pullWaitingSmall() {
        deckOn(pair, pair[0], waitingUi)
        toTheEnd()
        pulls("session-small-pull-waiting", toNext = true, 0.6f)
    }

    /** The transcripts of busy B's neighbors in [five], loaded ahead as a switch arms: idle A, and C asking a question. */
    private val fiveOthers = mapOf(
        "a" to SessionData.ui(SessionEvent.Snapshot(SessionDetail(five[0], SessionData.records + SessionData.said.rec))),
        "c" to SessionData.ui(SessionEvent.Snapshot(SessionDetail(SessionData.waiting.session.copy(id = "c"), SessionData.records + SessionData.said.rec))),
    )

    /**
     * Turns the crown [px] a frame until the deck switches: the first event of the turn stops at
     * an end, so it arms the switch. The clock then stands at the frame the switch starts.
     */
    private fun turnUntilSwitch(px: Float) {
        var events = 0
        while (deck.leaving == null) {
            rule.onRoot().performRotaryScrollInput { rotateToScrollVertically(px) }
            rule.mainClock.advanceTimeBy(16)
            check(++events < 30) { "the crown never switched" }
        }
    }

    /** Past the newest message, the crown opens the next session: it grows out of its card as B sinks and rises on. */
    @Test fun switchNext() {
        deckOn(five, SessionData.busy, busyUi, fiveOthers)
        turnUntilSwitch(40f)
        rule.frames("session-switch-next", 16, 60, 120, 200, 300, 450, 700)
    }

    /** Past the title, the previous session opens out of its card under the status line, and B sinks downward. */
    @Test fun switchPrevious() {
        deckOn(five, SessionData.busy, busyUi, fiveOthers)
        toTheTop()
        turnUntilSwitch(-40f)
        rule.frames("session-switch-previous", 16, 60, 120, 200, 300, 450, 700)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun switchSmall() {
        deckOn(five, SessionData.busy, busyUi, fiveOthers)
        turnUntilSwitch(40f)
        rule.frames("session-small-switch-next", 60, 200)
    }

    /** Back after a switch: the session shown shrinks into its own card, which the list centered behind it. */
    @Test fun closeAfterFlow() {
        deckOn(five, SessionData.busy, busyUi, fiveOthers)
        turnUntilSwitch(40f)
        rule.mainClock.advanceTimeBy(1_500)
        val back = rule.activity.onBackPressedDispatcher
        rule.runOnUiThread { back.dispatchOnBackStarted(BackEventCompat(10f, 200f, 0f, BackEventCompat.EDGE_LEFT)) }
        rule.runOnUiThread { back.dispatchOnBackProgressed(BackEventCompat(60f, 200f, 0.3f, BackEventCompat.EDGE_LEFT)) }
        rule.mainClock.advanceTimeBy(32)
        rule.runOnUiThread { back.onBackPressed() }
        rule.frames("session-close-after-flow", 0, 120, 240, 360)
    }

    /** Reduced motion: the peek only fades in and its ring fills, the transcript holds still, and a switch crossfades. */
    @Test fun reducedSwitch() {
        deckOn(five, SessionData.busy, busyUi, fiveOthers, MotionSpec.Reduced)
        pulls("session-reduced-pull-next", toNext = true, 0.6f)
        deck.showPull(toNext = true, 0f)
        turnUntilSwitch(40f)
        rule.frames("session-reduced-switch-next", 0, 60, 140)
    }

    /** One long crown turn up takes the transcript to its title. Its pull at the top springs back. */
    private fun toTheTop() {
        rule.onRoot().performRotaryScrollInput { rotateToScrollVertically(-8_000f) }
        rule.mainClock.advanceTimeBy(3_000)
    }

    /**
     * One long crown turn down takes the list to its end. Its pull at the end springs back. The
     * wait is two whole breaths of the waiting halo, so the halo stands where it did before the turn.
     */
    private fun toTheEnd() {
        rule.onRoot().performRotaryScrollInput { rotateToScrollVertically(8_000f) }
        rule.mainClock.advanceTimeBy(2L * Motion.BREATHE_MS)
    }

    /** A quick reply from the list: the button becomes the bubble that flies into the thread. */
    @Test fun replyFlight() {
        var ui by mutableStateOf(SessionData.ui(SessionData.snapshot, SessionData.said).onEvent(SessionEvent.Session(SessionData.busy.copy(status = SessionStatus.IDLE))))
        var last: String? = null
        rule.setContent {
            Watch {
                SessionView(
                    ui, "49a5c1f2", SessionData.NOW, null, false, listOf("continue", "yes, go ahead", "stop and summarize"), null, false, VoiceUi(),
                    SessionActions(send = { text, now ->
                        val (next, k) = ui.send(text, now)
                        ui = next
                        last = k
                        k
                    }),
                )
            }
        }
        rule.mainClock.advanceTimeBy(900)
        rule.onNodeWithContentDescription("More replies").performClick()
        rule.frames("reply-sheet", 120, 700)
        // The third reply sits at the bottom edge: bring it up, then tap it.
        rule.mainClock.autoAdvance = true
        rule.onNodeWithText("stop and summarize").performScrollTo()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithText("stop and summarize").performClick()
        rule.frames("reply-flight", 16, 60, 120, 200, 300, 420, 600)
        ui = ui.sent(last!!, SendVia.SOCKET)
        rule.frames("reply-check", 200, 600)
    }

    /** The chip under the thread: one tap, and it lifts into the thread as the bubble. */
    @Test fun chipFlight() {
        var ui by mutableStateOf(SessionData.ui(SessionData.snapshot, SessionData.said).onEvent(SessionEvent.Session(SessionData.busy.copy(status = SessionStatus.IDLE))))
        rule.setContent {
            Watch {
                SessionView(
                    ui, "49a5c1f2", SessionData.NOW, null, false, listOf("continue", "yes, go ahead"), null, false, VoiceUi(),
                    SessionActions(send = { text, now -> ui.send(text, now).let { (n, k) -> ui = n; k } }),
                )
            }
        }
        rule.mainClock.advanceTimeBy(900)
        rule.onNodeWithText("continue").performClick()
        rule.frames("chip-flight", 16, 60, 120, 200, 300, 450, 700)
    }
}
