package dev.rmng.watch.wear.shots

import androidx.activity.ComponentActivity
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.RadioButton
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.PendingTool
import dev.rmng.watch.shared.SendVia
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.shared.ToolInFlight
import dev.rmng.watch.shared.Rec
import dev.rmng.watch.shared.RecKind
import dev.rmng.watch.shared.SessionEvent
import dev.rmng.watch.wear.core.Handoff
import dev.rmng.watch.wear.core.Line
import dev.rmng.watch.wear.core.LinkNotice
import dev.rmng.watch.wear.face.FaceState
import dev.rmng.watch.wear.ui.HandoffDialogs
import dev.rmng.watch.wear.ui.LocalPinch
import dev.rmng.watch.wear.ui.PinchGestures
import dev.rmng.watch.wear.io.Hearing
import dev.rmng.watch.wear.io.OrbRequest
import dev.rmng.watch.wear.ui.HostChatActions
import dev.rmng.watch.wear.ui.HostChatView
import dev.rmng.watch.wear.ui.ListScreen
import dev.rmng.watch.wear.ui.ReplySheet
import dev.rmng.watch.wear.ui.ScreenshotView
import dev.rmng.watch.wear.ui.SessionsUi
import dev.rmng.watch.wear.ui.SessionsView
import dev.rmng.watch.wear.ui.ShotUi
import dev.rmng.watch.wear.ui.Title
import dev.rmng.watch.wear.ui.RemoteView
import dev.rmng.watch.wear.ui.UsageView
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import dev.rmng.watch.wear.ui.faceItems
import dev.rmng.watch.wear.ui.listItem
import dev.rmng.watch.wear.ui.surface
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasText
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.ChatMessage
import dev.rmng.watch.shared.ChatRole
import dev.rmng.watch.shared.ChatSnapshot
import dev.rmng.watch.wear.core.ChatUi
import dev.rmng.watch.wear.core.Link
import dev.rmng.watch.wear.core.SessionUi
import dev.rmng.watch.wear.data.FleetLive
import dev.rmng.watch.wear.net.LinkStatus
import dev.rmng.watch.wear.ui.CloneActions
import dev.rmng.watch.wear.ui.CloneView
import dev.rmng.watch.wear.ui.FakeAmbientModeManager
import dev.rmng.watch.wear.ui.FleetView
import dev.rmng.watch.wear.ui.SessionActions
import dev.rmng.watch.wear.ui.SessionView
import dev.rmng.watch.wear.ui.VoiceUi
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The ambient form of the screens (DESIGN.md, "Ambient"). The four the operator leaves up (the
 * fleet, a clone, a working and a waiting session) are shot interactive, in ambient, and as
 * they wake, and so are a link's notice, a session with the double pinch on, and an Open on
 * phone dialog. The others are shot in ambient. Each ambient shot lights at most [MAX_LIT] of
 * the round screen.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class AmbientShots {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val ambient = FakeAmbientModeManager()
    private val now = 1_764_400_000_000L

    private val chat = ChatUi(
        chat = ChatSnapshot(
            busy = true,
            activity = "⚙ bash: cargo test -p control-server",
            messages = listOf(
                ChatMessage("1", ChatRole.USER, "add the slim watch summary route"),
                ChatMessage("2", ChatRole.ASSISTANT, "The route is in and dedupes by value. Running the server tests now."),
            ),
        ),
        link = Link.LIVE,
    )

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    @Test fun fleet() = cycle("ambient-fleet") {
        FleetView(ShotData.fleet, now - 60_000, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), now, {}, {}, {})
    }

    @Test fun clone() = cycle("ambient-clone") {
        CloneView("we-161", ShotData.fleet.clone("we-161"), false, chat, null, false, CloneActions())
    }

    @Test fun workingSession() = cycle("ambient-session") {
        Session(SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.bash))
    }

    @Test fun waitingSession() = cycle("ambient-waiting") {
        Session(SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.waiting))
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun fleetSmall() = cycle("ambient-fleet-small") {
        FleetView(ShotData.fleet, now - 60_000, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), now, {}, {}, {})
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun waitingSessionSmall() = cycle("ambient-waiting-small") {
        Session(SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.waiting))
    }

    /** A link the fleet could not follow: the notice chip as an outline. */
    @Test fun linkNotice() = cycle("ambient-link") {
        FleetView(ShotData.fleet, now - 60_000, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), now, {}, {}, {}, notice = LinkNotice.Missing("we-999"))
    }

    /**
     * A working session with the double pinch on, its hint playing on Speak as the wrist drops:
     * the dimmed screen shows no hint, nothing takes the pinch, and the hint does not come back
     * on wake.
     */
    @Test fun sessionWithThePinch() {
        val gestures = PinchGestures(enabled = true, record = true)
        cycle(
            "ambient-pinch",
            before = {
                rule.runOnIdle { gestures.hint() }
                rule.mainClock.advanceTimeBy(700)
            },
            inAmbient = { assertEquals(emptyList<String>(), gestures.labels) },
        ) {
            CompositionLocalProvider(LocalPinch provides gestures) {
                Session(SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.bash))
            }
        }
        rule.mainClock.advanceTimeBy(1_000)
        assertEquals(listOf("speak"), gestures.labels)
    }

    /** A long tool result's Open on phone pill, as an outline. */
    @Test fun openOnPhonePill() = still("ambient-tool-phone") {
        val ui = SessionData.ui(
            SessionData.snapshot,
            SessionData.said,
            SessionEvent.Record(Rec(RecKind.TOOL, SessionData.NOW / 1000 - 250, "git log --stat -n 20", tool = "Bash")),
            SessionEvent.Record(Rec(RecKind.RESULT, SessionData.NOW / 1000 - 248, LONG_RESULT)),
        )
        val tool = ui.lines.last { it is Line.Tool }.key
        SessionView(ui.toggle(tool), "49a5c1f2", SessionData.NOW, null, false, emptyList(), null, false, VoiceUi(), SessionActions(openOnPhone = {}))
    }

    /**
     * "Phone not connected" over the screenshot: the dialog steps aside in ambient, with the
     * image and the buttons, and comes back as the screen wakes. Shot with every window, as a
     * dialog has its own.
     */
    @Test fun handoffDialog() {
        rule.setContent {
            Watch(ambient) {
                ScreenshotView("we-142", ShotUi(brightScreen()), onRefresh = {}, onOpenOnPhone = {})
                HandoffDialogs(Handoff.NoPhone, onDismiss = {})
            }
        }
        rule.screenFrames("ambient-handoff-0interactive", 900)
        ambient.enter()
        rule.screenFrames("ambient-handoff", 1_000)
        assertTrue("the dialog steps aside", rule.onAllNodes(hasText("Phone not connected")).fetchSemanticsNodes().isEmpty())
        assertFalse("the dimmed screen keeps a frame loop", rule.hasPendingWork())
        ambient.exit()
        rule.screenFrames("ambient-handoff-wake", 900)
        assertTrue("the dialog is back", rule.onAllNodes(hasText("Phone not connected")).fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun sessions() = still("ambient-sessions") {
        SessionsView(SessionsUi(sessionList), "Watch summary route", SessionData.NOW, onSession = {})
    }

    @Test fun hostChat() = still("ambient-chat") {
        HostChatView(ChatUi().onSnapshot(chat.chat!!), "Watch summary route", null, false, null, false, VoiceUi(), HostChatActions())
    }

    @Test fun usage() = still("ambient-usage") { UsageView(ShotData.accounts, now) }

    /** Twelve accounts, scrolled to the rows: each row's card is an outline. */
    @Test fun usageRows() = still("ambient-usage-rows") {
        UsageView(ShotData.manyAccounts, now, rememberTransformingLazyColumnState(initialAnchorItemIndex = 4))
    }

    @Test fun remote() = still("ambient-remote") { RemoteView(ShotData.fleet.copy(selected = "we-161"), activate = {}, onClone = {}) }

    @Config(qualifiers = Screens.SMALL)
    @Test fun remoteSmall() = still("ambient-remote-small") { RemoteView(ShotData.fleet.copy(selected = "we-142"), activate = {}, onClone = {}) }

    @Test fun screenshot() = still("ambient-shot") { ScreenshotView("we-142", ShotUi(brightScreen()), onRefresh = {}) }

    @Test fun voiceOrb() = still("ambient-voice") {
        SessionView(
            ui = SessionData.ui(SessionData.snapshot, SessionData.said),
            sid = "49a5c1f2",
            now = SessionData.NOW,
            notice = null,
            busy = false,
            quickReplies = emptyList(),
            reading = null,
            speaking = false,
            voice = VoiceUi(request = OrbRequest(false, null), hearing = Hearing.Listening("looks good, run clippy"), level = { 0.6f }),
            actions = SessionActions(),
        )
    }

    @Test fun replySheet() = still("ambient-replies") {
        ReplySheet(listOf("continue", "yes, go ahead", "looks good, commit and push"), enabled = true, onSend = { _, _, _ -> }, onType = {}, onClose = {})
    }

    /** Settings' stock components: their containers go with the ambient color scheme. */
    @Test fun settings() = still("ambient-settings") {
        ListScreen { spec ->
            item { Title("Settings", spec) }
            item {
                Button(onClick = {}, modifier = Modifier.listItem(this, spec), colors = ButtonDefaults.filledTonalButtonColors(), transformation = surface(spec), label = { Text("Server URL") }, secondaryLabel = { Text("https://box.lan") })
            }
            item {
                SwitchButton(checked = true, onCheckedChange = {}, modifier = Modifier.listItem(this, spec), transformation = surface(spec), label = { Text("Haptics") })
            }
            item {
                RadioButton(selected = true, onSelect = {}, modifier = Modifier.listItem(this, spec), transformation = surface(spec), label = { Text("Auto") })
            }
            faceItems(FaceState.Ready, spec) {}
        }
    }

    /**
     * [screen] settled, then in ambient, where it lights at most [MAX_LIT] of the screen and
     * has no frame loop left.
     */
    private fun still(name: String, screen: @Composable () -> Unit) {
        rule.setContent { Watch(ambient) { screen() } }
        rule.mainClock.advanceTimeBy(1800)
        ambient.enter()
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(1000)
        rule.shot(name)
        val lit = litShare()
        println("LIT $name ambient $lit")
        assertTrue("$name lights ${"%.1f".format(lit * 100)}% of the screen", lit <= MAX_LIT)
        assertFalse("$name keeps a frame loop in ambient", rule.hasPendingWork())
    }

    private val sessionList = listOf(
        AgentSession("a1", Agent.CLAUDE, title = "Watch summary route", status = SessionStatus.BUSY, since = SessionData.NOW - 4 * 60_000, send = SendVia.TMUX, keys = true,
            tool = ToolInFlight("Bash", "cargo test -p control-server", 12), lastSaid = "The route is in and dedupes by value."),
        AgentSession("a2", Agent.CLAUDE, title = "Fix login redirect", status = SessionStatus.WAITING, waitingFor = "permission prompt", since = SessionData.NOW - 60_000, send = SendVia.SOCKET,
            pending = PendingTool("Bash", "rm -rf target")),
        AgentSession("a3", Agent.CODEX, title = "Ledger tail for workflows", status = SessionStatus.IDLE, since = SessionData.NOW - 20 * 60_000, send = SendVia.TMUX,
            lastSaid = "Done. The workflow agents now show up in the ledger with their labels."),
    )

    /** A bright desktop: in ambient none of it may show. */
    private fun brightScreen(): ImageBitmap {
        val b = Bitmap.createBitmap(912, 570, Bitmap.Config.ARGB_8888)
        Canvas(b).drawColor(0xFFE5E7EB.toInt())
        return b.asImageBitmap()
    }

    /**
     * [screen] settled, then in ambient (checked for its lit share), then waking: the frames
     * of the return. [before] runs before the interactive shot, [inAmbient] after the ambient one.
     */
    private fun cycle(name: String, before: () -> Unit = {}, inAmbient: () -> Unit = {}, screen: @Composable () -> Unit) {
        rule.setContent { Watch(ambient) { screen() } }
        rule.mainClock.advanceTimeBy(1600)
        before()
        rule.shot("$name-0interactive")
        ambient.enter()
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(32)
        rule.shot(name)
        val lit = litShare()
        println("LIT $name ambient $lit")
        assertTrue("$name lights ${"%.1f".format(lit * 100)}% of the screen", lit <= MAX_LIT)
        inAmbient()
        ambient.exit()
        rule.frames("$name-wake", 16, 120, 240, 400)
    }

    @Composable
    private fun Session(ui: SessionUi) {
        SessionView(
            ui = ui,
            sid = "49a5c1f2",
            now = SessionData.NOW,
            notice = null,
            busy = false,
            quickReplies = listOf("continue", "yes, go ahead", "looks good, commit and push"),
            reading = null,
            speaking = false,
            voice = VoiceUi(),
            actions = SessionActions(),
        )
    }

    /** The share of the round screen's pixels lit above [LIT_LUMA]. */
    private fun litShare(): Float = litShare(rule.onRoot().captureToImage().toPixelMap().let { map ->
        IntArray(map.width * map.height) { i ->
            val c = map[i % map.width, i / map.width]
            luma(c.red, c.green, c.blue)
        } to map.width
    })
}

/** A tool result longer than the 900 characters the watch shows. */
private val LONG_RESULT = (1..24).joinToString("\n") { i -> "a1b2c3$i  crates/control-server/src/web.rs | ${10 + i} +++++---" }

/** The most an ambient screen may light: Google's always-on rule keeps 85% of it black. */
const val MAX_LIT = 0.15f

/** A pixel at or under this luma (0 to 255) counts as black. */
const val LIT_LUMA = 16

/** Rec. 709 luma of a color with channels 0 to 1, in 0 to 255. */
fun luma(r: Float, g: Float, b: Float): Int = ((0.2126f * r + 0.7152f * g + 0.0722f * b) * 255f).toInt()

/** The share of the inscribed circle's pixels whose luma is over [LIT_LUMA], from (lumas, width). */
fun litShare(image: Pair<IntArray, Int>): Float {
    val (lumas, w) = image
    val h = lumas.size / w
    val r = minOf(w, h) / 2f
    val cx = w / 2f
    val cy = h / 2f
    var inside = 0
    var lit = 0
    for (y in 0 until h) {
        for (x in 0 until w) {
            val dx = x + 0.5f - cx
            val dy = y + 0.5f - cy
            if (dx * dx + dy * dy > r * r) continue
            inside++
            if (lumas[y * w + x] > LIT_LUMA) lit++
        }
    }
    return lit.toFloat() / inside
}
