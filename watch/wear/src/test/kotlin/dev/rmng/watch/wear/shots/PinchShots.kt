package dev.rmng.watch.wear.shots

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import dev.rmng.watch.wear.ui.TalkActions
import dev.rmng.watch.wear.ui.TalkView
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.SessionEvent
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.wear.core.ChatUi
import dev.rmng.watch.wear.core.Link
import dev.rmng.watch.wear.core.SessionUi
import dev.rmng.watch.wear.data.FleetLive
import dev.rmng.watch.wear.io.Hearing
import dev.rmng.watch.wear.io.OrbRequest
import dev.rmng.watch.wear.net.LinkStatus
import dev.rmng.watch.wear.ui.CloneActions
import dev.rmng.watch.wear.ui.CloneView
import dev.rmng.watch.wear.ui.FleetView
import dev.rmng.watch.wear.ui.LocalPinch
import dev.rmng.watch.wear.ui.PinchGestures
import dev.rmng.watch.wear.ui.SessionActions
import dev.rmng.watch.wear.ui.SessionView
import dev.rmng.watch.wear.ui.SessionsUi
import dev.rmng.watch.wear.ui.SessionsView
import dev.rmng.watch.wear.ui.VoiceUi
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.MotionSpec
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The double pinch's hints, where the pinch will act. The system decides when a hint plays: the
 * tests play it at once, as the system would ask for it.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class PinchShots {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val gestures = PinchGestures(enabled = true, record = true)

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    private fun show(motion: MotionSpec = MotionSpec.Full, content: @Composable () -> Unit) {
        rule.setContent {
            Watch {
                CompositionLocalProvider(LocalPinch provides gestures, LocalMotion provides motion) { content() }
            }
        }
        rule.mainClock.advanceTimeBy(1_500)
    }

    /** Plays the hint of what [label] names, and captures it at each time in [atMs]. */
    private fun hint(prefix: String, label: String, vararg atMs: Long) {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(32)
        assertEquals(listOf(label), gestures.labels)
        rule.runOnIdle { gestures.hint() }
        rule.frames(prefix, *atMs)
    }

    private val idle = SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.bash, SessionData.bashDone)
        .onEvent(SessionEvent.Session(SessionData.busy.copy(status = SessionStatus.IDLE)))

    @Composable
    private fun Session(ui: SessionUi = idle, voice: VoiceUi = VoiceUi()) {
        SessionView(ui, "49a5c1f2", SessionData.NOW, null, false, emptyList(), null, false, voice, SessionActions())
    }

    /** At the newest row: Speak's mic and label give way to the pinching hand, then come back. */
    @Test fun speak() {
        show { Session() }
        hint("pinch-speak", "speak", 16, 150, 450, 700, 1000, 1400, 1900)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun speakSmall() {
        show { Session() }
        hint("pinch-small-speak", "speak", 700)
    }

    /** Reduced motion: the hand swaps in with no pop, and only its drawing moves. */
    @Test fun speakReduced() {
        show(MotionSpec.Reduced) { Session() }
        hint("pinch-reduced-speak", "speak", 16, 700, 1400)
    }

    /** Scrolled up: the scroll bar shows at 3 o'clock, with the hand in a bubble beside it. */
    @Test fun newestRow() {
        show { Session() }
        rule.onNode(hasScrollAction()).performTouchInput { swipeDown(durationMillis = 300) }
        rule.mainClock.advanceTimeBy(1_500)
        hint("pinch-end", "go to the newest message", 16, 300, 600, 900, 1300, 2000)
    }

    /** The voice screen with words: Send now's arrow gives way to the hand. */
    @Test fun sendNow() {
        show { Session(voice = VoiceUi(request = OrbRequest(false, null), hearing = Hearing.Listening("looks good, run clippy and then commit"), level = { 0.4f })) }
        hint("pinch-send", "send now", 16, 450, 700, 1100)
    }

    @Test fun tryAgain() {
        show { Session(voice = VoiceUi(request = OrbRequest(false, null), hearing = Hearing.Missed("Didn't catch that", again = true))) }
        hint("pinch-retry", "try again", 700)
    }

    /** The card the count leads with: its title and line give way to the hand, its dot stays. */
    @Test fun fleet() {
        show { FleetView(ShotData.fleet, SessionData.NOW, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), SessionData.NOW, {}, {}, {}) }
        hint("pinch-fleet", "open Fix login redirect", 16, 450, 700, 1100, 1900)
    }

    /** A session waits: the Sessions icon gives way to the hand, in the button's amber. */
    @Test fun clone() {
        show { CloneView("we-142", ShotData.fleet.clone("we-142"), true, ChatUi(link = Link.LIVE), null, false, CloneActions()) }
        hint("pinch-clone", "sessions", 450, 700, 1100)
    }

    /** The 41 mm fleet: the lead's card stands low, so the scroll hint asks for the pinch that brings it up. */
    @Config(qualifiers = Screens.SMALL)
    @Test fun fleetSmall() {
        show { FleetView(ShotData.fleet, SessionData.NOW, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), SessionData.NOW, {}, {}, {}) }
        hint("pinch-small-fleet-bring", "show Fix login redirect", 600)
        rule.mainClock.advanceTimeBy(1_500)
        rule.runOnIdle { gestures.pinch() }
        rule.mainClock.advanceTimeBy(1_500)
        hint("pinch-small-fleet", "open Fix login redirect", 700)
    }

    /**
     * The waiting session's card stands low: the list's scroll bar carries the hint, a pinch
     * brings the card to the middle, and then the card carries it.
     */
    @Test fun sessions() {
        val asks = SessionData.busy.copy(id = "asks", title = "Fix login redirect", status = SessionStatus.WAITING, waitingFor = "input needed")
        show { SessionsView(SessionsUi(listOf(SessionData.busy, asks)), "we-142", SessionData.NOW, onSession = {}) }
        hint("pinch-sessions-bring", "show Fix login redirect", 600, 900)
        rule.mainClock.advanceTimeBy(1_500)
        rule.runOnIdle { gestures.pinch() }
        rule.mainClock.advanceTimeBy(1_500)
        hint("pinch-sessions", "open Fix login redirect", 450, 700, 1100)
    }

    /** A waiting session: "Talk it through" under the keys, its wave giving way to the hand. */
    @Test fun talkItThrough() {
        show { Session(ui = SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.waiting)) }
        rule.onNode(hasScrollAction()).performTouchInput { swipeUp(durationMillis = 300) }
        rule.mainClock.advanceTimeBy(1_500)
        hint("pinch-talk", "talk it through", 450, 700)
    }

    /** A Talk proposal card: Confirm's check gives way to the hand. */
    @Test fun talkConfirm() {
        show { TalkView(TalkData.live.copy(card = TalkData.answer), TalkData.session, { 0f }, TalkActions()) }
        hint("pinch-talk-confirm", "confirm", 450, 700)
    }
}
