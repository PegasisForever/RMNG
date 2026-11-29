package dev.rmng.watch.wear.shots

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.PendingTool
import dev.rmng.watch.shared.Rec
import dev.rmng.watch.shared.RecKind
import dev.rmng.watch.shared.SendVia
import dev.rmng.watch.shared.SessionDetail
import dev.rmng.watch.shared.SessionEvent
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.wear.core.Line
import dev.rmng.watch.wear.core.SessionUi
import dev.rmng.watch.wear.core.SpeechText
import dev.rmng.watch.wear.io.Hearing
import dev.rmng.watch.wear.io.OrbRequest
import dev.rmng.watch.wear.io.Reading
import dev.rmng.watch.wear.ui.SessionActions
import dev.rmng.watch.wear.ui.SessionView
import dev.rmng.watch.wear.ui.ThreadChrome
import dev.rmng.watch.wear.ui.VoiceUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The session of Session.dc.html: "Watch summary route", Claude, busy for 4 minutes. */
object SessionData {
    const val NOW = 1_764_400_000_000L
    private const val T0 = NOW / 1000 - 300

    val busy = AgentSession(
        id = "49a5c1f2-8d1e",
        agent = Agent.CLAUDE,
        title = "Watch summary route",
        status = SessionStatus.BUSY,
        since = NOW - 4 * 60_000,
        send = SendVia.TMUX,
        keys = true,
        lastSaid = "Adding the route next to the stats bus.",
    )

    val records = listOf(
        Rec(RecKind.USER, T0, "add the slim watch summary route", op = true),
        Rec(RecKind.ASSISTANT, T0 + 5, "Adding the route next to the stats bus, so it reuses the value dedupe."),
        Rec(RecKind.TOOL, T0 + 10, "crates/control-server/src/web.rs", tool = "Edit"),
        Rec(RecKind.RESULT, T0 + 11, "The file crates/control-server/src/web.rs has been updated."),
        Rec(RecKind.TOOL, T0 + 14, "explore the stats bus", tool = "Task"),
        Rec(RecKind.ASSISTANT, T0 + 16, "StatsBus::publish compares by value before it sends.", sc = true, a = "read:api"),
        Rec(RecKind.RESULT, T0 + 18, "StatsBus::publish compares by value."),
    )

    val snapshot = SessionEvent.Snapshot(SessionDetail(busy, records))
    val said = SessionEvent.Record(Rec(RecKind.ASSISTANT, T0 + 40, "The route is in and dedupes by value. Running the server tests now."))
    val bash = SessionEvent.Record(Rec(RecKind.TOOL, T0 + 41, "cargo test -p control-server", tool = "Bash"))
    val bashDone = SessionEvent.Record(Rec(RecKind.RESULT, T0 + 60, "test result: ok. 214 passed; 0 failed (+3120 bytes)"))

    val waiting = SessionEvent.Session(
        busy.copy(
            title = "Fix login redirect",
            status = SessionStatus.WAITING,
            waitingFor = "input needed",
            pending = PendingTool(
                "AskUserQuestion",
                """{"questions":[{"question":"Which session store should the redirect fix use?","header":"Store","options":[{"label":"Keep the cookie store","description":"x"},{"label":"Move to the server store","description":"y"},{"label":"Something else","description":"z"}],"multiSelect":false}]}""",
            ),
        ),
    )

    /** A question with four options: four number keys over Esc. */
    val waitingFour = SessionEvent.Session(
        (waiting.session).copy(
            pending = PendingTool(
                "AskUserQuestion",
                """{"questions":[{"question":"Which store?","header":"Store","options":[{"label":"Cookie","description":"x"},{"label":"Server","description":"y"},{"label":"Redis","description":"z"},{"label":"None","description":"w"}],"multiSelect":false}]}""",
            ),
        ),
    )

    fun ui(vararg events: SessionEvent): SessionUi = events.fold(SessionUi()) { u, e -> u.onEvent(e) }
}

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class SessionShots {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var ui by mutableStateOf(SessionUi())
    private var request by mutableStateOf<OrbRequest?>(null)
    private var hearing by mutableStateOf<Hearing>(Hearing.Idle)
    private var level by mutableFloatStateOf(0f)
    private var reading by mutableStateOf<Reading?>(null)
    private var speaking by mutableStateOf(false)
    private lateinit var chrome: ThreadChrome
    private var lastKey: String? = null

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    private fun session(start: SessionUi) {
        ui = start
        rule.setContent {
            Watch {
                chrome = androidx.compose.runtime.remember { ThreadChrome() }
                SessionView(
                    ui = ui,
                    sid = "49a5c1f2",
                    now = SessionData.NOW,
                    notice = null,
                    busy = false,
                    quickReplies = listOf("continue", "yes, go ahead", "looks good, commit and push"),
                    reading = reading,
                    speaking = speaking,
                    voice = VoiceUi(
                        request = request,
                        hearing = hearing,
                        level = { level },
                        cancel = { hearing = Hearing.Idle },
                        closed = { request = null },
                    ),
                    actions = SessionActions(send = { text, now ->
                        val (next, key) = ui.send(text, now)
                        ui = next
                        lastKey = key
                        key
                    }),
                    chrome = chrome,
                )
            }
        }
        rule.mainClock.advanceTimeBy(900)
    }

    /** New assistant text slides up and types out, a tool starts, then its result lands. */
    @Test fun busyLive() {
        session(SessionData.ui(SessionData.snapshot))
        rule.shot("session-busy-0")
        ui = ui.onEvent(SessionData.said)
        rule.frames("session-said", 16, 60, 120, 200, 300, 450, 800)
        ui = ui.onEvent(SessionData.bash)
        rule.frames("session-tool", 16, 120, 300, 600, 900)
        ui = ui.onEvent(SessionData.bashDone)
        rule.frames("session-check", 16, 50, 100, 160, 260, 420, 700)
    }

    /** The session asks a question: the halo turns amber and the key row rises. */
    @Test fun waiting() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said))
        ui = ui.onEvent(SessionData.waiting)
        rule.frames("session-waiting", 16, 60, 120, 180, 260, 380, 560, 900, 1500)
    }

    /** Speak: the button grows into the orb, words come in, the orb becomes a bubble that lands. */
    @Test fun voiceOrb() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.bash, SessionData.bashDone).onEvent(SessionEvent.Session(SessionData.busy.copy(status = SessionStatus.IDLE))))
        hearing = Hearing.Starting
        request = OrbRequest(false, chrome.speakBounds)
        rule.frames("voice-open", 16, 50, 100, 160, 240, 360, 560)
        hearing = Hearing.Listening("")
        level = 0.2f
        rule.frames("voice-listen", 300, 900)
        hearing = Hearing.Listening("looks good")
        level = 0.7f
        rule.frames("voice-words", 16, 100, 200, 320)
        hearing = Hearing.Listening("looks good, run clippy and then commit")
        level = 0.45f
        rule.frames("voice-words2", 16, 120, 240, 400, 900)
        level = 0f
        hearing = Hearing.Heard("looks good, run clippy and then commit")
        rule.frames("voice-send", 16, 50, 100, 160, 240, 340, 460, 620)
        ui = ui.sent(lastKey!!, SendVia.TMUX)
        rule.frames("voice-check", 16, 60, 120, 200, 320, 600)
    }

    /** A swipe or a pause closes the orb without its exit animation: the session comes back whole. */
    @Test fun orbClosedWithoutItsExitLeavesTheScreenWhole() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said))
        hearing = Hearing.Listening("")
        request = OrbRequest(false, null)
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(600)
        assertTrue(chrome.orb.open.value > 0.5f)
        request = null
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(32)
        assertEquals(0f, chrome.orb.open.value)
    }

    /** The recognizer reports an error just after its result: the orb still closes. */
    @Test fun aLateRecognizerErrorDoesNotStrandTheOrb() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said))
        hearing = Hearing.Listening("continue")
        request = OrbRequest(false, null)
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(600)
        hearing = Hearing.Heard("continue")
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(50)
        hearing = Hearing.Missed("Didn't catch that", again = true)
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(800)
        assertNull(request)
        assertEquals(0f, chrome.orb.open.value)
    }

    @Test fun interruptOrb() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said))
        hearing = Hearing.Listening("stop and summarize")
        level = 0.6f
        request = OrbRequest(true, null)
        rule.frames("voice-interrupt", 700)
    }

    @Test fun missed() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said))
        hearing = Hearing.Missed("Didn't catch that", again = true)
        request = OrbRequest(false, null)
        rule.frames("voice-missed", 700)
    }

    /** A send fails: the bubble shakes and offers Retry. */
    @Test fun sendFails() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said))
        val (next, key) = ui.send("continue", false)
        ui = next
        rule.frames("send-pending", 300)
        ui = ui.failed(key, "HTTP 502")
        rule.frames("send-failed", 16, 70, 140, 210, 280, 420, 700)
    }

    /** A send times out after it went out: "Maybe sent" and Send again, then its echo lands. */
    @Test fun sendUnsure() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said).onEvent(SessionEvent.Session(SessionData.busy.copy(status = SessionStatus.IDLE))))
        val (next, key) = ui.send("continue", false)
        ui = next
        rule.frames("send-unsure-pending", 300)
        ui = ui.ended(key, dev.rmng.watch.wear.core.SendFailure.of(java.io.InterruptedIOException("The phone did not answer in 25 s")))
        rule.frames("send-unsure", 16, 300)
        ui = ui.onEvent(SessionEvent.Record(Rec(RecKind.USER, SessionData.NOW / 1000, "continue", op = true)))
        rule.frames("send-unsure-echo", 16, 200, 600)
    }

    /**
     * A question with four options: the question scrolls to the top, and one crown turn down
     * the four number keys stand over Esc, which grows from the bottom edge.
     */
    @Test fun waitingFour() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said))
        ui = ui.onEvent(SessionData.waitingFour)
        rule.frames("session-waiting4", 900)
        rule.onNode(hasScrollAction()).performTouchInput { swipeUp(durationMillis = 300) }
        rule.frames("session-waiting4-keys", 300, 1200)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun waitingFourSmall() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said))
        ui = ui.onEvent(SessionData.waitingFour)
        rule.frames("session-small-waiting4", 900)
        rule.onNode(hasScrollAction()).performTouchInput { swipeUp(durationMillis = 300) }
        rule.frames("session-small-waiting4-keys", 300, 1200)
    }

    /** Read aloud: the word being said lights up and the equalizer moves. */
    @Test fun readAloud() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said))
        val line = ui.lines.last { it is Line.Said } as Line.Said
        val spoken = SpeechText.of(line.text)
        speaking = true
        val words = Regex("\\S+").findAll(spoken).toList()
        reading = Reading(line.key, spoken, words[0].range.first, words[0].range.last + 1)
        rule.frames("read-0", 16, 200)
        reading = Reading(line.key, spoken, words[1].range.first, words[1].range.last + 1)
        rule.frames("read-1", 16, 60, 140, 260)
        reading = Reading(line.key, spoken, words[6].range.first, words[6].range.last + 1)
        rule.frames("read-6", 16, 120, 300)
    }

    /** Scrolled up while records arrive: the "N new" pill rises and pulses once. */
    @Test fun newPill() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said))
        rule.onNode(hasScrollAction()).performTouchInput { swipeDown(durationMillis = 300) }
        rule.mainClock.advanceTimeBy(800)
        ui = ui.onEvent(SessionData.bash)
        ui = ui.onEvent(SessionData.bashDone)
        rule.frames("session-newpill", 16, 120, 300, 600, 1000)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun small() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.bash))
        rule.frames("session-small", 400)
        ui = ui.onEvent(SessionData.waiting)
        rule.frames("session-small-waiting", 16, 200, 500, 900)
        hearing = Hearing.Listening("looks good, run clippy")
        level = 0.5f
        request = OrbRequest(false, null)
        rule.frames("voice-small", 900)
    }
}

