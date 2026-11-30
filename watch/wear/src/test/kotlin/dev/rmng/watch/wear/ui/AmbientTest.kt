package dev.rmng.watch.wear.ui

import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.ChatMessage
import dev.rmng.watch.shared.ChatRole
import dev.rmng.watch.shared.ChatSnapshot
import dev.rmng.watch.shared.Rec
import dev.rmng.watch.shared.RecKind
import dev.rmng.watch.shared.SessionEvent
import dev.rmng.watch.wear.core.ChatUi
import dev.rmng.watch.wear.core.Handoff
import dev.rmng.watch.wear.core.Line
import dev.rmng.watch.wear.core.Link
import dev.rmng.watch.wear.core.LinkNotice
import dev.rmng.watch.wear.core.SessionUi
import dev.rmng.watch.wear.data.FleetLive
import dev.rmng.watch.wear.io.Haptics
import dev.rmng.watch.wear.net.LinkStatus
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.shots.SessionData
import dev.rmng.watch.wear.shots.ShotData
import dev.rmng.watch.wear.shots.Watch
import dev.rmng.watch.wear.ui.motion.Ambient
import dev.rmng.watch.wear.ui.motion.AmbientTimeSource
import dev.rmng.watch.wear.ui.motion.HapticChoreographer
import dev.rmng.watch.wear.ui.motion.LocalAmbient
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import dev.rmng.watch.wear.ui.motion.burnInShift
import dev.rmng.watch.wear.ui.motion.collectAsHeldState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Ambient mode (DESIGN.md, "Ambient"): once the wrist drops, no screen keeps a frame loop, and
 * what the screen shows changes on the ambient tick only.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class AmbientTest {
    @get:Rule val rule = createComposeRule()

    private val ambient = FakeAmbientModeManager()
    private val now = 1_764_400_000_000L

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    /** The snapshot state writes applied while [block] runs: every recomposition and redraw starts from one. */
    private fun writesDuring(block: () -> Unit): Int {
        var writes = 0
        val handle = Snapshot.registerApplyObserver { changed, _ -> writes += changed.size }
        try {
            block()
            Snapshot.sendApplyNotifications()
        } finally {
            handle.dispose()
        }
        return writes
    }

    private fun show(content: @Composable () -> Unit) {
        rule.setContent { Watch(ambient) { content() } }
        rule.mainClock.advanceTimeBy(1_600)
    }

    /**
     * Enters ambient and lets the screen settle: the ambient form lands in one frame, and a
     * transition already under way (the scaffold fading its scroll indicator) ends within
     * [SETTLE_MS].
     */
    private fun enterAmbient(burnIn: Boolean = false) {
        ambient.enter(burnIn)
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(SETTLE_MS)
    }

    /**
     * Interactive, [content] keeps a frame loop (its comets and dots move). In ambient it has
     * no pending work, and a minute of clock writes no state, so nothing recomposes or draws.
     */
    private fun assertStillInAmbient(content: @Composable () -> Unit) {
        show(content)
        assertTrue("a frame loop runs before ambient", rule.hasPendingWork())
        assertTrue("the screen moves before ambient", writesDuring { rule.mainClock.advanceTimeBy(500) } > 0)
        enterAmbient()
        assertFalse("a frame loop still runs in ambient", rule.hasPendingWork())
        assertEquals(0, writesDuring { rule.mainClock.advanceTimeBy(60_000) })
        assertFalse(rule.hasPendingWork())
    }

    @Test fun theFleetHoldsStillInAmbient() = assertStillInAmbient {
        FleetView(ShotData.fleet, now - 60_000, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), now, {}, {}, {})
    }

    @Test fun aWorkingCloneHoldsStillInAmbient() = assertStillInAmbient {
        val chat = ChatUi(
            chat = ChatSnapshot(busy = true, activity = "⚙ bash: cargo test", messages = listOf(ChatMessage("1", ChatRole.ASSISTANT, "Running the tests now."))),
            link = Link.LIVE,
        )
        CloneView("we-161", ShotData.fleet.clone("we-161"), false, chat, null, false, CloneActions())
    }

    @Test fun aWorkingSessionHoldsStillInAmbient() = assertStillInAmbient {
        Session(SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.bash))
    }

    @Test fun aWaitingSessionHoldsStillInAmbient() = assertStillInAmbient {
        Session(SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.waiting))
    }

    @Composable
    private fun Session(ui: SessionUi, actions: SessionActions = SessionActions()) {
        SessionView(ui, "49a5c1f2", SessionData.NOW, null, false, listOf("continue"), null, false, VoiceUi(), actions)
    }

    @Test fun aLinkNoticeHoldsStillInAmbient() = assertStillInAmbient {
        FleetView(ShotData.fleet, now - 60_000, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), now, {}, {}, {}, notice = LinkNotice.Missing("we-999"))
    }

    /** A link's notice that times out while the wrist is down stays until the tick, then goes with no motion. */
    @Test fun aLinkNoticeGoesOnTheTick() {
        var notice by mutableStateOf<LinkNotice?>(LinkNotice.Missing("we-999"))
        show { FleetView(ShotData.fleet, now - 60_000, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), now, {}, {}, {}, notice = notice) }
        enterAmbient()
        notice = null
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeByFrame()
        rule.onNode(hasText("No clone we-999")).assertExists()
        assertEquals(0, writesDuring { rule.mainClock.advanceTimeBy(30_000) })
        rule.onNode(hasText("No clone we-999")).assertExists()
        ambient.tick()
        rule.mainClock.advanceTimeBy(100)
        rule.onNode(hasText("No clone we-999")).assertDoesNotExist()
        assertFalse(rule.hasPendingWork())
    }

    /** The double pinch on: a working session, its Speak and its pinch registered. */
    @Test fun aSessionWithThePinchHoldsStillInAmbient() = assertStillInAmbient {
        CompositionLocalProvider(LocalPinch provides PinchGestures(enabled = true, record = true)) {
            Session(SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.bash))
        }
    }

    /**
     * A pinch hint that plays as the wrist drops stops at once: the card is back at rest within
     * a frame of the ambient form, and the hint's hand never draws on the dimmed screen.
     */
    @Test fun aPinchHintStopsAsTheWristDrops() {
        val gestures = PinchGestures(enabled = true, record = true)
        show {
            CompositionLocalProvider(LocalPinch provides gestures) {
                FleetView(ShotData.fleet, now - 60_000, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), now, {}, {}, {})
            }
        }
        rule.runOnIdle { gestures.hint() }
        rule.mainClock.advanceTimeBy(300)
        ambient.enter()
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(100)
        assertEquals(emptyList<String>(), gestures.labels)
        assertEquals("the hint moves in ambient", 0, writesDuring { rule.mainClock.advanceTimeBy(10_000) })
        assertFalse(rule.hasPendingWork())
    }

    /**
     * A hint past its start delay, the hand drawing, as the wrist drops: the drawing leaves the
     * dimmed screen with the hint, so its animation does not run on there.
     */
    @Test fun aPinchHintPastItsStartLeavesNothingRunning() {
        val gestures = PinchGestures(enabled = true, record = true)
        show {
            CompositionLocalProvider(LocalPinch provides gestures) {
                FleetView(ShotData.fleet, now - 60_000, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), now, {}, {}, {})
            }
        }
        rule.runOnIdle { gestures.hint() }
        rule.mainClock.advanceTimeBy(700)
        ambient.enter()
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(100)
        assertEquals("the hand draws in ambient", 0, writesDuring { rule.mainClock.advanceTimeBy(1_000) })
        assertFalse(rule.hasPendingWork())
    }

    /**
     * The double pinch on and a session scrolled up, so its scroll hint is composed though
     * hidden: new rows that reach the dimmed screen on a tick snap it to its new place.
     */
    @Test fun aScrolledUpSessionsScrollHintSnapsOnATick() {
        var ui by mutableStateOf(SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.bash))
        val gestures = PinchGestures(enabled = true, record = true)
        show { CompositionLocalProvider(LocalPinch provides gestures) { Session(ui) } }
        rule.onNode(hasScrollAction()).performTouchInput { swipeDown(durationMillis = 300) }
        rule.mainClock.advanceTimeBy(5_000)
        assertEquals(listOf("go to the newest message"), gestures.labels)
        enterAmbient()
        assertFalse(rule.hasPendingWork())
        ui = ui.onEvent(SessionEvent.Record(Rec(RecKind.ASSISTANT, SessionData.NOW / 1000 - 5, "The server tests pass. Next the client.")))
        Snapshot.sendApplyNotifications()
        // The new row lays out over a few frames, as it does with the pinch off.
        rule.mainClock.advanceTimeBy(100)
        assertFalse("the scroll hint moves in ambient", rule.hasPendingWork())
    }

    /** Show on desk's confirm steps aside while the screen is dimmed, and comes back on wake. */
    @Test fun showOnDesksConfirmStepsAsideInAmbient() {
        show {
            ScreenshotView("we-142", ShotUi(), onRefresh = {}, onOpenOnPhone = {})
            DeskConfirm(visible = true, onDismiss = {}, onConfirm = {})
        }
        rule.onNode(hasText("Show on desk?")).assertExists()
        enterAmbient()
        rule.onNode(hasText("Show on desk?")).assertDoesNotExist()
        assertEquals("the dialog steps aside", 1, windows())
        ambient.exit()
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNode(hasText("Show on desk?")).assertExists()
    }

    @Test fun theOpenOnPhonePillHoldsStillInAmbient() = assertStillInAmbient {
        val ui = SessionData.ui(
            SessionData.snapshot,
            SessionData.said,
            SessionEvent.Record(Rec(RecKind.TOOL, SessionData.NOW / 1000 - 250, "git log --stat -n 20", tool = "Bash")),
            SessionEvent.Record(Rec(RecKind.RESULT, SessionData.NOW / 1000 - 248, "x".repeat(1_200))),
            SessionData.bash,
        )
        val tool = ui.lines.first { it is Line.Tool && it.result != null }.key
        Session(ui.toggle(tool), SessionActions(openOnPhone = {}))
    }

    /** The windows on screen: the app's, and one more while a dialog shows. */
    private fun windows(): Int = rule.onAllNodes(isRoot()).fetchSemanticsNodes().size

    /**
     * Open on phone's dialog, its ring filling, steps aside while the screen is dimmed: no dialog
     * window and no frame loop. It comes back on wake.
     */
    @Test fun aHandoffDialogStepsAsideInAmbient() {
        show {
            ScreenshotView("we-142", ShotUi(), onRefresh = {}, onOpenOnPhone = {})
            HandoffDialogs(Handoff.Opening, onDismiss = {})
        }
        assertEquals("the dialog shows", 2, windows())
        assertTrue("its ring fills", rule.hasPendingWork())
        enterAmbient()
        assertEquals("the dialog steps aside", 1, windows())
        assertFalse(rule.hasPendingWork())
        assertEquals(0, writesDuring { rule.mainClock.advanceTimeBy(60_000) })
        ambient.exit()
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(1_000)
        assertEquals("the dialog is back", 2, windows())
    }

    /** A failure says why in text: it steps aside too, and comes back on wake. */
    @Test fun aHandoffFailureStepsAsideInAmbient() {
        show {
            ScreenshotView("we-142", ShotUi(), onRefresh = {}, onOpenOnPhone = {})
            HandoffDialogs(Handoff.NoPhone, onDismiss = {})
        }
        rule.onNode(hasText("Phone not connected")).assertExists()
        enterAmbient()
        rule.onNode(hasText("Phone not connected")).assertDoesNotExist()
        assertFalse(rule.hasPendingWork())
        ambient.exit()
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNode(hasText("Phone not connected")).assertExists()
    }

    /**
     * While the wrist is down the fleet lets go of the attention buzz, so the repository plays it
     * as the event arrives (FleetHapticsTest). The fleet takes the buzz back once the wake ends.
     */
    @Test fun theDimmedFleetLeavesTheBuzzToTheRepository() {
        var claims = 0
        show { ClaimAttentionBuzz({ claimed -> if (claimed) claims++ else claims-- }, covered = false) }
        assertEquals(1, claims)
        enterAmbient()
        assertEquals(0, claims)
        ambient.exit()
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(1_000)
        assertEquals(1, claims)
    }

    /**
     * A clone that starts to need the operator while the wrist is down: the ring shows it on the
     * tick and again as the screen wakes, and buzzes neither time.
     */
    @Test fun theDimmedRingPlaysNoAttentionBuzz() {
        var plays = 0
        val haptics = HapticChoreographer(Haptics(ApplicationProvider.getApplicationContext()) { plays++; false })
        val summary = MutableStateFlow(ShotData.fleet)
        show {
            CompositionLocalProvider(LocalHaptics provides haptics) {
                val s by summary.collectAsHeldState()
                FleetView(s, now - 60_000, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), now, {}, {}, {})
            }
        }
        enterAmbient()
        summary.value = ShotData.fleetAlert
        ambient.tick()
        rule.mainClock.advanceTimeBy(1_500)
        summary.value = ShotData.fleetAlert.copy(attention = ShotData.fleetAlert.attention + "we-163")
        ambient.exit()
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(1_500)
        assertEquals(0, plays)
    }

    /** A tick changes the dimmed screen in one frame, then it is still again. */
    @Test fun aTickDrawsOneFrame() {
        show { FleetView(ShotData.fleet, now - 60_000, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), now, {}, {}, {}) }
        enterAmbient()
        assertTrue("the time text waits for the tick", ambient.waiters > 0)
        val writes = writesDuring {
            ambient.tick()
            rule.mainClock.advanceTimeByFrame()
        }
        assertTrue(writes > 0)
        assertFalse(rule.hasPendingWork())
        assertEquals(0, writesDuring { rule.mainClock.advanceTimeBy(30_000) })
    }

    /** Data that streams in while the wrist is down waits for the tick. Raising the wrist shows the newest at once. */
    @Test fun liveDataWaitsForTheTick() {
        val flow = MutableStateFlow(1)
        val shown = mutableListOf<Int>()
        show {
            val value by flow.collectAsHeldState()
            SideEffect { shown += value }
            BasicText("$value")
        }
        enterAmbient()
        flow.value = 2
        rule.mainClock.advanceTimeBy(20_000)
        flow.value = 3
        rule.mainClock.advanceTimeBy(20_000)
        assertEquals(1, shown.last())
        ambient.tick()
        rule.mainClock.advanceTimeByFrame()
        assertEquals(3, shown.last())
        flow.value = 4
        rule.mainClock.advanceTimeBy(1_000)
        assertEquals(3, shown.last())
        ambient.exit()
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeByFrame()
        assertEquals(4, shown.last())
        flow.value = 5
        rule.mainClock.advanceTimeByFrame()
        assertEquals(5, shown.last())
        assertEquals(listOf(1, 3, 4, 5), shown.distinct())
    }

    /** An age on screen moves with the ticks in ambient, not every [NOW_PERIOD_MS]. */
    @Test fun nowMovesOnTicksInAmbient() {
        var wall = 1_000L
        val seen = mutableListOf<Long>()
        show {
            val t = rememberNow(clock = { wall })
            SideEffect { seen += t }
        }
        enterAmbient()
        wall = 2_000L
        rule.mainClock.advanceTimeBy(NOW_PERIOD_MS * 3)
        assertEquals(1_000L, seen.last())
        ambient.tick()
        rule.mainClock.advanceTimeByFrame()
        assertEquals(2_000L, seen.last())
        wall = 3_000L
        val asleep = seen.size
        ambient.exit()
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(100)
        // The first frame of the wake already shows it: no frame draws the age from before ambient.
        assertEquals("waking reads the clock", listOf(3_000L), seen.drop(asleep).distinct())
    }

    /** In ambient the curved time changes with the tick, so the time and the screen change together. */
    @Test fun theTimeChangesOnTheTick() {
        var wall = 10 * 60_000L
        val times = mutableListOf<String>()
        show {
            val state = LocalAmbient.current
            val source = remember(state) { AmbientTimeSource(state, "HH:mm") { wall } }
            val time = source.currentTime()
            SideEffect { times += time }
        }
        enterAmbient()
        val first = times.last()
        wall += 60_000L
        rule.mainClock.advanceTimeBy(60_000)
        assertEquals(first, times.last())
        ambient.tick()
        rule.mainClock.advanceTimeByFrame()
        assertNotEquals(first, times.last())
    }

    /** With burn-in protection the screen steps through its burn-in positions, one per tick. */
    @Test fun burnInMovesTheScreenEachTick() {
        show { Box(Modifier.size(20.dp).testTag("probe")) }
        val home = rule.onNodeWithTag("probe").fetchSemanticsNode().positionInRoot
        enterAmbient(burnIn = true)
        for (tick in 1..3) {
            ambient.tick()
            rule.mainClock.advanceTimeByFrame()
            val at = rule.onNodeWithTag("probe").fetchSemanticsNode().positionInRoot - home
            val step = burnInShift(tick)
            assertEquals(step.x.toFloat(), at.x, 0.01f)
            assertEquals(step.y.toFloat(), at.y, 0.01f)
        }
        ambient.exit()
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(1_000)
        assertEquals(home, rule.onNodeWithTag("probe").fetchSemanticsNode().positionInRoot)
    }

    /** Without burn-in protection the screen holds its place in ambient. */
    @Test fun noBurnInNoShift() {
        show { Box(Modifier.size(20.dp).testTag("probe")) }
        val home = rule.onNodeWithTag("probe").fetchSemanticsNode().positionInRoot
        enterAmbient(burnIn = false)
        ambient.tick()
        rule.mainClock.advanceTimeByFrame()
        assertEquals(home, rule.onNodeWithTag("probe").fetchSemanticsNode().positionInRoot)
    }

    /** The return from ambient: the parts fill back in over [dev.rmng.watch.wear.ui.motion.Motion.MEDIUM_MS]. */
    @Test fun theWakeTakesAMoment() {
        lateinit var state: Ambient
        show { state = LocalAmbient.current }
        enterAmbient()
        assertEquals(1f, state.dim)
        ambient.exit()
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(160)
        assertTrue("half way: ${state.dim}", state.dim > 0f && state.dim < 1f)
        rule.mainClock.advanceTimeBy(400)
        assertEquals(0f, state.dim)
    }

    /**
     * Under reduced motion the parts come back in a short fade, not a cut. The test turns on
     * reduced motion through "Remove animations". The test's frame clock does not scale tweens
     * by that setting, so the fade runs as it does under Wear's own reduce motion setting.
     */
    @Test fun theWakeIsAFadeUnderReducedMotion() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        Settings.Global.putFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        lateinit var state: Ambient
        show { state = LocalAmbient.current }
        enterAmbient()
        ambient.exit()
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(48)
        assertTrue("part way: ${state.dim}", state.dim > 0f && state.dim < 1f)
        rule.mainClock.advanceTimeBy(112)
        assertEquals(0f, state.dim)
    }
}

/** The time a transition under way when the wrist drops may take to end. */
private const val SETTLE_MS = 1_000L
