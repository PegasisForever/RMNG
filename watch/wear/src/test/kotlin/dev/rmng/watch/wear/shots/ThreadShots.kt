package dev.rmng.watch.wear.shots

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.ChatMessage
import dev.rmng.watch.shared.ChatRole
import dev.rmng.watch.shared.ChatSnapshot
import dev.rmng.watch.shared.PendingTool
import dev.rmng.watch.shared.SendVia
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.shared.ToolInFlight
import dev.rmng.watch.wear.core.ChatUi
import dev.rmng.watch.wear.ui.HostChatActions
import dev.rmng.watch.wear.ui.HostChatView
import dev.rmng.watch.wear.ui.ReplySheet
import dev.rmng.watch.wear.ui.SessionsUi
import dev.rmng.watch.wear.ui.SessionsView
import dev.rmng.watch.wear.ui.ThreadChrome
import dev.rmng.watch.wear.ui.VoiceUi
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class ThreadShots {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val now = SessionData.NOW

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    private val sessions = listOf(
        AgentSession("a1", Agent.CLAUDE, title = "Watch summary route", status = SessionStatus.BUSY, since = now - 4 * 60_000, send = SendVia.TMUX, keys = true,
            tool = ToolInFlight("Bash", "cargo test -p control-server", 12), lastSaid = "The route is in and dedupes by value."),
        AgentSession("a2", Agent.CLAUDE, title = "Fix login redirect", status = SessionStatus.WAITING, waitingFor = "permission prompt", since = now - 60_000, send = SendVia.SOCKET,
            pending = PendingTool("Bash", "rm -rf target")),
        AgentSession("a3", Agent.CODEX, title = "Ledger tail for workflows", status = SessionStatus.IDLE, since = now - 20 * 60_000, send = SendVia.TMUX,
            lastSaid = "Done. The workflow agents now show up in the ledger with their labels."),
        AgentSession("a4", Agent.CURSOR, name = "cursor-main", status = SessionStatus.IDLE, since = now - 3_600_000),
    )

    @Test fun sessionsEntry() {
        rule.setContent { Watch { SessionsView(SessionsUi(sessions), "Watch summary route", now, onSession = {}) } }
        rule.frames("sessions-entry", 16, 80, 160, 260, 400, 700, 1300)
    }

    @Test fun sessionsLoadingAndEmpty() {
        var ui by mutableStateOf(SessionsUi())
        rule.setContent { Watch { SessionsView(ui, "Watch summary route", now, onSession = {}) } }
        rule.frames("sessions-loading", 400)
        ui = SessionsUi(emptyList())
        rule.frames("sessions-empty", 600)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun sessionsSmall() {
        rule.setContent { Watch { SessionsView(SessionsUi(sessions), "Watch summary route", now, onSession = {}) } }
        rule.frames("sessions-small", 1300)
    }

    private val chat = ChatSnapshot(
        busy = true,
        activity = "⚙ bash: cargo test -p control-server",
        messages = listOf(
            ChatMessage("1", ChatRole.USER, "add the slim watch summary route"),
            ChatMessage("2", ChatRole.ASSISTANT, "On it. I'll put it next to the stats bus."),
        ),
    )

    @Test fun hostChat() {
        var ui by mutableStateOf(ChatUi().onSnapshot(chat))
        rule.setContent {
            Watch {
                HostChatView(ui, "Watch summary route", null, false, null, false, VoiceUi(), HostChatActions(), remember { ThreadChrome() })
            }
        }
        rule.frames("chat-busy", 900)
        ui = ui.onSnapshot(
            chat.copy(
                busy = false,
                activity = null,
                messages = chat.messages + ChatMessage("3", ChatRole.ASSISTANT, "The route is in and dedupes by value. The server tests pass."),
            ),
        )
        rule.frames("chat-reply", 16, 120, 260, 420, 700)
    }

    /** The reply list rises; a tap on a reply sends it and the list sinks away. */
    @Test fun replySheet() {
        var sent by mutableStateOf<String?>(null)
        rule.setContent {
            Watch {
                ReplySheet(
                    replies = listOf("continue", "yes, go ahead", "looks good, commit and push", "stop and summarize"),
                    enabled = true,
                    onSend = { text, _, _ -> sent = text },
                    onType = {},
                    onClose = {},
                )
            }
        }
        rule.frames("replies-open", 16, 80, 160, 260, 400, 700)
        rule.onNodeWithText("yes, go ahead").performClick()
        rule.frames("replies-send", 16, 80, 160, 260)
    }
}
