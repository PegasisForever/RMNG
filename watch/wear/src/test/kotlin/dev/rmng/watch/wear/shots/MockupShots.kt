package dev.rmng.watch.wear.shots

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.performTouchInput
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
import dev.rmng.watch.wear.core.Link
import dev.rmng.watch.wear.core.SessionUi
import dev.rmng.watch.wear.data.FleetLive
import dev.rmng.watch.wear.io.Hearing
import dev.rmng.watch.wear.io.OrbRequest
import dev.rmng.watch.wear.net.LinkStatus
import dev.rmng.watch.wear.ui.FleetView
import dev.rmng.watch.wear.ui.SessionView
import dev.rmng.watch.wear.ui.UsageView
import dev.rmng.watch.wear.ui.VoiceUi
import java.time.OffsetDateTime
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The six screens of the device-scale mockups (the `.dc.html` artboards in `watch/design/mockups`) with the
 * mockups' own data, at rest: `align-<name>.png`, for side-by-side sheets against the artboards.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class MockupShots {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    private val now = SessionData.NOW
    private val t0 = now / 1000 - 300

    /** Session.dc.html: the operator's message, two tools and the reply, busy for 4 minutes. */
    private val sessionRecords = listOf(
        Rec(RecKind.USER, t0, "add the slim watch summary route", op = true),
        Rec(RecKind.TOOL, t0 + 10, "crates/control-server/src/web.rs", tool = "Edit"),
        Rec(RecKind.RESULT, t0 + 11, "The file crates/control-server/src/web.rs has been updated."),
        Rec(RecKind.TOOL, t0 + 14, "cargo test -p control-server", tool = "Bash"),
        Rec(RecKind.ASSISTANT, t0 + 16, "The route is in and dedupes by value. Running the server tests now."),
    )

    private val busy = AgentSession(
        id = "49a5c1f2-8d1e",
        agent = Agent.CLAUDE,
        title = "Watch summary route",
        status = SessionStatus.BUSY,
        since = now - 4 * 60_000,
        send = SendVia.TMUX,
        keys = true,
    )

    private fun session(ui: () -> SessionUi, voice: VoiceUi = VoiceUi()) {
        rule.setContent {
            Watch {
                SessionView(
                    ui = ui(),
                    sid = "49a5c1f2",
                    now = now,
                    notice = null,
                    busy = false,
                    quickReplies = emptyList(),
                    reading = null,
                    speaking = false,
                    voice = voice,
                    actions = dev.rmng.watch.wear.ui.SessionActions(),
                )
            }
        }
    }

    @Test fun main() {
        rule.setContent {
            Watch { FleetView(ShotData.fleet, now - 60_000, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), now, {}, {}, {}) }
        }
        rule.frames("align-main", 2600)
        // Below the fold: the working rows, then the idle rows, which recede.
        rule.onNode(hasScrollAction()).performTouchInput { swipeUp(durationMillis = 400) }
        rule.frames("align-main-rows", 400, 1600)
        rule.onNode(hasScrollAction()).performTouchInput { swipeUp(durationMillis = 400) }
        rule.frames("align-main-end", 400, 1600)
    }

    @Test fun session() {
        val ui = SessionUi().onEvent(SessionEvent.Snapshot(SessionDetail(busy, sessionRecords)))
        session({ ui })
        rule.frames("align-session", 2600)
    }

    @Test fun voice() {
        val idle = SessionUi().onEvent(SessionEvent.Snapshot(SessionDetail(busy.copy(status = SessionStatus.IDLE), sessionRecords)))
        session({ idle }, VoiceUi(request = OrbRequest(false, null), hearing = Hearing.Listening("looks good, run clippy and then commit"), level = { 0.3f }))
        rule.frames("align-voice", 2600)
    }

    @Test fun waiting() {
        val waiting = busy.copy(
            title = "Fix login redirect",
            status = SessionStatus.WAITING,
            waitingFor = "input needed",
            pending = PendingTool(
                "AskUserQuestion",
                """{"questions":[{"question":"Which session store should the redirect fix use?","header":"Store","options":[{"label":"Keep the cookie store","description":"x"},{"label":"Move to the server store","description":"y"},{"label":"Something else","description":"z"}],"multiSelect":false}]}""",
            ),
        )
        val start = SessionUi().onEvent(SessionEvent.Snapshot(SessionDetail(busy.copy(title = "Fix login redirect"), sessionRecords)))
        var ui by mutableStateOf(start)
        session({ ui })
        rule.mainClock.advanceTimeBy(900)
        ui = start.onEvent(SessionEvent.Session(waiting))
        rule.frames("align-waiting", 2600)
    }

    @Test fun usage() {
        // Usage.dc.html's pace tick is at 58% of the week: 70.6 hours before the Friday reset.
        val at = OffsetDateTime.parse("2026-12-01T10:24:00Z").toInstant().toEpochMilli()
        rule.setContent { Watch { UsageView(ShotData.accounts, at) } }
        rule.frames("align-usage", 2600)
    }
}
