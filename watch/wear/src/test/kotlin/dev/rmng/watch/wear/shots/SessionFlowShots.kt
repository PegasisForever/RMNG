package dev.rmng.watch.wear.shots

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.SendVia
import dev.rmng.watch.shared.SessionEvent
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.wear.ui.SessionActions
import dev.rmng.watch.wear.ui.SessionView
import dev.rmng.watch.wear.ui.SessionsUi
import dev.rmng.watch.wear.ui.SessionsView
import dev.rmng.watch.wear.ui.VoiceUi
import dev.rmng.watch.wear.ui.motion.ExpandOrigin
import dev.rmng.watch.wear.ui.motion.ExpandingOverlay
import dev.rmng.watch.wear.ui.motion.LocalExpandOrigin
import dev.rmng.watch.wear.ui.motion.coveredBy
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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
