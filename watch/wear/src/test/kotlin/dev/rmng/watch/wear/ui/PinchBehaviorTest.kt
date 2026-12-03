package dev.rmng.watch.wear.ui

import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import dev.rmng.watch.shared.SessionEvent
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.shared.rmngDataStore
import dev.rmng.watch.wear.core.ChatUi
import dev.rmng.watch.wear.core.Link
import dev.rmng.watch.wear.core.SessionUi
import dev.rmng.watch.wear.data.FleetLive
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.io.Haptics
import dev.rmng.watch.wear.io.Hearing
import dev.rmng.watch.wear.io.OrbRequest
import dev.rmng.watch.wear.net.LinkStatus
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.shots.SessionData
import dev.rmng.watch.wear.shots.ShotData
import dev.rmng.watch.wear.shots.Watch
import dev.rmng.watch.wear.ui.motion.ExpandingOverlay
import dev.rmng.watch.wear.ui.motion.HapticChoreographer
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import dev.rmng.watch.wear.ui.motion.LocalMotion
import dev.rmng.watch.wear.ui.motion.MotionSpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * What a double pinch does on each screen. Robolectric dispatches no gestures, so a recording
 * [PinchGestures] shows what registered, and its [PinchGestures.pinch] does what the gesture
 * library does with a pinch.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class PinchBehaviorTest {
    @get:Rule val rule = createComposeRule()

    private var gestures by mutableStateOf(PinchGestures(enabled = true, record = true))

    /** Each haptic of the app's vocabulary asks the Haptics setting first: this counts the asks. */
    private var haptics = 0
    private val choreographer = HapticChoreographer(Haptics(ApplicationProvider.getApplicationContext()) { haptics++; false })

    private var ui by mutableStateOf(SessionUi())
    private var request by mutableStateOf<OrbRequest?>(null)
    private var hearing by mutableStateOf<Hearing>(Hearing.Idle)
    private var speaks = 0
    private var talks = 0
    private var talkOpen by mutableStateOf(false)
    private var starts = 0
    private var finishes = 0
    private lateinit var list: TransformingLazyColumnState

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    /** Ambient mode for the tests that dim the screen. The others run without a manager, as before. */
    private var ambient: FakeAmbientModeManager? = null

    @Composable
    private fun Pinchable(motion: MotionSpec = MotionSpec.Full, content: @Composable () -> Unit) {
        Watch(ambient) {
            CompositionLocalProvider(LocalPinch provides gestures, LocalHaptics provides choreographer, LocalMotion provides motion) { content() }
        }
    }

    private val idle = SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.bash, SessionData.bashDone)
        .onEvent(SessionEvent.Session(SessionData.busy.copy(status = SessionStatus.IDLE)))

    private fun session(start: SessionUi, motion: MotionSpec = MotionSpec.Full) {
        ui = start
        rule.setContent {
            Pinchable(motion) {
                list = rememberTransformingLazyColumnState()
                SessionView(
                    ui = ui,
                    sid = "49a5c1f2",
                    now = SessionData.NOW,
                    notice = null,
                    busy = false,
                    quickReplies = emptyList(),
                    reading = null,
                    speaking = false,
                    voice = VoiceUi(
                        request = request,
                        hearing = hearing,
                        speak = { _, _ -> speaks++ },
                        start = { starts++ },
                        finish = { finishes++ },
                        cancel = { hearing = Hearing.Idle },
                        closed = { request = null },
                    ),
                    actions = SessionActions(talk = { talks++ }),
                    state = list,
                    talkOpen = talkOpen,
                )
            }
        }
        settle()
    }

    private fun settle(ms: Long = 1_500) {
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(ms)
    }

    private fun pinch() {
        rule.runOnIdle { gestures.pinch() }
        settle()
    }

    @Test fun theReplyLoopIsNewestRowThenSpeakThenSend() {
        session(idle)
        assertEquals(listOf("speak"), gestures.labels)

        rule.onNode(hasScrollAction()).performTouchInput { swipeDown(durationMillis = 300) }
        settle()
        assertTrue(list.canScrollForward)
        assertEquals(listOf("go to the newest message"), gestures.labels)

        pinch()
        assertFalse(list.canScrollForward)
        assertEquals(listOf("speak"), gestures.labels)

        pinch()
        assertEquals(1, speaks)

        // The voice screen opens over the session, which lets go of the pinch.
        hearing = Hearing.Listening("")
        request = OrbRequest(false, null)
        settle()
        assertEquals(emptyList<String>(), gestures.labels)
        hearing = Hearing.Listening("looks good, commit it")
        settle()
        assertEquals(listOf("send now"), gestures.labels)
        pinch()
        assertEquals(1, finishes)
    }

    @Test fun eachPinchPlaysOneHapticThroughTheHapticsSetting() {
        session(idle)
        assertTrue(gestures.quiet)
        rule.onNode(hasScrollAction()).performTouchInput { swipeDown(durationMillis = 300) }
        settle()
        haptics = 0
        pinch()
        assertEquals(1, haptics)
        // Speak's own press haptic, as a tap plays it.
        pinch()
        assertEquals(2, haptics)
        assertEquals(1, speaks)
    }

    @Test fun aWaitingSessionsPinchStartsTalkAndAnswersNothing() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.waiting))
        assertEquals(listOf("talk it through"), gestures.labels)
        rule.onNode(hasScrollAction()).performTouchInput { swipeDown(durationMillis = 300) }
        settle()
        assertEquals("scrolled up, it still starts Talk", listOf("talk it through"), gestures.labels)
        haptics = 0
        pinch()
        assertEquals(1, talks)
        assertEquals(0, speaks)
        assertEquals(1, haptics)
        // The call opens over the session, which lets go of the pinch.
        talkOpen = true
        settle()
        assertEquals(emptyList<String>(), gestures.labels)
    }

    @Test fun theVoiceScreenOverAWaitingSessionTakesNoPinch() {
        session(SessionData.ui(SessionData.snapshot, SessionData.said, SessionData.waiting))
        hearing = Hearing.Listening("the cookie store")
        request = OrbRequest(false, null)
        settle()
        assertEquals(emptyList<String>(), gestures.labels)
    }

    @Test fun theInterruptVoiceScreenTakesNoPinch() {
        session(idle)
        hearing = Hearing.Listening("stop and summarize")
        request = OrbRequest(true, null)
        settle()
        assertEquals(emptyList<String>(), gestures.labels)
        hearing = Hearing.Missed("Didn't catch that", again = true)
        settle()
        assertEquals(emptyList<String>(), gestures.labels)
    }

    @Test fun aMissTakesThePinchForTryAgain() {
        session(idle)
        hearing = Hearing.Missed("Didn't catch that", again = true)
        request = OrbRequest(false, null)
        settle()
        assertEquals(listOf("try again"), gestures.labels)
        val before = starts
        pinch()
        assertEquals(before + 1, starts)
    }

    @Test fun belowApi37NothingRegisters() {
        assertFalse(PinchGestures.forThisWatch().enabled)
        gestures = PinchGestures(enabled = false, record = true)
        session(idle)
        assertEquals(emptyList<String>(), gestures.labels)
        rule.onNode(hasScrollAction()).performTouchInput { swipeDown(durationMillis = 300) }
        settle()
        assertEquals(emptyList<String>(), gestures.labels)
    }

    private fun fleet(front: Boolean, opened: MutableList<String>) {
        rule.setContent {
            Pinchable {
                FleetView(ShotData.fleet, SessionData.NOW, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), SessionData.NOW, { opened += it }, {}, {}, front = front)
            }
        }
        settle()
    }

    @Test fun theFleetOpensTheCloneItsCountLeadsWith() {
        val opened = mutableListOf<String>()
        fleet(front = true, opened)
        assertEquals(listOf("open Fix login redirect"), gestures.labels)
        pinch()
        assertEquals(listOf("we-142"), opened)
    }

    /** The 41 mm screen shows the lead's card under the count's fold: a pinch brings it up, the next opens it. */
    @Config(qualifiers = Screens.SMALL)
    @Test fun theFleetBringsTheLeadIntoViewFirstOnTheSmallScreen() {
        val opened = mutableListOf<String>()
        fleet(front = true, opened)
        assertEquals(listOf("show Fix login redirect"), gestures.labels)
        haptics = 0
        pinch()
        assertEquals(1, haptics)
        assertEquals(emptyList<String>(), opened)
        assertEquals(listOf("open Fix login redirect"), gestures.labels)
        pinch()
        assertEquals(listOf("we-142"), opened)
    }

    /**
     * The dimmed screen shows no hint, so the operator cannot see what a pinch would do: nothing
     * takes it in ambient. The pinch comes back with the wrist.
     */
    @Test fun nothingTakesThePinchInAmbient() {
        val dims = FakeAmbientModeManager().also { ambient = it }
        val opened = mutableListOf<String>()
        fleet(front = true, opened)
        assertEquals(listOf("open Fix login redirect"), gestures.labels)
        dims.enter()
        settle()
        assertEquals(emptyList<String>(), gestures.labels)
        dims.exit()
        settle()
        assertEquals(listOf("open Fix login redirect"), gestures.labels)
        pinch()
        assertEquals(listOf("we-142"), opened)
    }

    /**
     * The system delivers a pinch as the wrist drops, before the frame that takes the
     * registration away: the element neither presses, so it plays no click, nor acts.
     */
    @Test fun aPinchAsTheWristDropsDoesNothing() {
        val dims = FakeAmbientModeManager().also { ambient = it }
        var opened = 0
        clone("we-142") { opened++ }
        assertEquals(listOf("sessions"), gestures.labels)
        haptics = 0
        dims.enter()
        gestures.pinch()
        settle()
        assertEquals(0, haptics)
        assertEquals(0, opened)
    }

    /** A session scrolled up: neither the way to the newest message nor Speak takes a pinch in ambient. */
    @Test fun aDimmedSessionTakesNoPinch() {
        val dims = FakeAmbientModeManager().also { ambient = it }
        session(idle)
        rule.onNode(hasScrollAction()).performTouchInput { swipeDown(durationMillis = 300) }
        settle()
        assertEquals(listOf("go to the newest message"), gestures.labels)
        dims.enter()
        settle()
        assertEquals(emptyList<String>(), gestures.labels)
        dims.exit()
        settle()
        assertEquals(listOf("go to the newest message"), gestures.labels)
    }

    @Test fun aFleetUnderAnOpenCloneTakesNoPinch() {
        fleet(front = false, mutableListOf())
        assertEquals(emptyList<String>(), gestures.labels)
    }

    private fun clone(id: String, sessions: () -> Unit) {
        rule.setContent {
            Pinchable {
                CloneView(id, ShotData.fleet.clone(id), id in ShotData.fleet.attention, dev.rmng.watch.wear.core.ChatUi(link = Link.LIVE), null, false, CloneActions(sessions = sessions))
            }
        }
        settle()
    }

    @Test fun theClonePressesSessionsWhileASessionWaits() {
        var opened = 0
        clone("we-142") { opened++ }
        assertEquals(listOf("sessions"), gestures.labels)
        pinch()
        assertEquals(1, opened)
    }

    /**
     * A clone that faded in (reduced motion, or a link) lets go of the pinch as soon as a back
     * starts to close it, so a pinch aimed at the fleet coming into view does not press its Sessions.
     */
    @Test fun aClosingCloneTakesNoPinch() {
        var open by mutableStateOf(true)
        lateinit var back: OnBackPressedDispatcher
        rule.setContent {
            Pinchable(MotionSpec.Reduced) {
                back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
                if (open) {
                    ExpandingOverlay("we-142", onClosed = { open = false }) { transform ->
                        CloneView("we-142", ShotData.fleet.clone("we-142"), true, ChatUi(link = Link.LIVE), null, false, CloneActions(sessions = {}), transform = transform)
                    }
                }
            }
        }
        settle()
        assertEquals(listOf("sessions"), gestures.labels)
        rule.runOnIdle { back.onBackPressed() }
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(48)
        assertTrue("still closing", open)
        assertEquals(emptyList<String>(), gestures.labels)
        settle()
        assertFalse(open)
    }

    /**
     * Through WearNav: a pinch on the fleet opens the clone its count leads with, and then only
     * that clone's Sessions holds the pinch, not the fleet under it.
     */
    @Test fun aCloneOpenOverTheFleetHoldsThePinchAlone() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // The rmng DataStore is one instance for the whole Robolectric sandbox.
        runBlocking {
            context.rmngDataStore.edit { it.clear() }
            SummaryCache(context).save(ShotData.fleet)
        }
        rule.setContent { Pinchable { WearNav() } }
        // The stored summary is read on background threads: wait for it in real time.
        val until = System.currentTimeMillis() + 10_000
        while (context.graph.fleet.summary.value == null) {
            check(System.currentTimeMillis() < until) { "the fleet never loaded" }
            Thread.sleep(5)
            shadowOf(Looper.getMainLooper()).idle()
            settle(16)
        }
        settle()
        assertEquals(listOf("open Fix login redirect"), gestures.labels)
        pinch()
        assertEquals(listOf("sessions"), gestures.labels)
    }

    @Test fun aCloneWithNoWaitingSessionTakesNoPinch() {
        clone("we-163") {}
        assertEquals(emptyList<String>(), gestures.labels)
    }

    @Test fun theSessionsListOpensItsFirstWaitingSession() {
        val opened = mutableListOf<String>()
        val asks = SessionData.busy.copy(id = "asks", title = "Fix login redirect", status = SessionStatus.WAITING)
        rule.setContent {
            Pinchable { SessionsView(SessionsUi(listOf(SessionData.busy, asks)), "we-142", SessionData.NOW, onSession = { opened += it }) }
        }
        settle()
        // Its card stands low on the round screen: the list brings it up first.
        assertEquals(listOf("show Fix login redirect"), gestures.labels)
        pinch()
        assertEquals(listOf("open Fix login redirect"), gestures.labels)
        pinch()
        assertEquals(listOf("asks"), opened)
    }

    /** The list under an open session lets go of the pinch: only the session holds it, once it has grown. */
    @Test fun aSessionOpenOverTheListHoldsThePinchAlone() {
        val asks = SessionData.busy.copy(id = "asks", title = "Fix login redirect", status = SessionStatus.WAITING)
        val done = SessionData.busy.copy(status = SessionStatus.IDLE)
        rule.setContent {
            Pinchable {
                SessionsDestination(SessionsUi(listOf(asks, done)), "we-142") { slot ->
                    SessionView(
                        if (slot.sid == done.id) idle else SessionUi(), slot.sid, SessionData.NOW, null, false, emptyList(), null, false, VoiceUi(), SessionActions(),
                        transform = slot.transform,
                        deck = slot.deck,
                        active = slot.active,
                    )
                }
            }
        }
        settle()
        assertEquals(1, gestures.labels.size)
        rule.onNode(hasText(done.displayTitle) and hasClickAction()).performClick()
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(100)
        // Growing out of its card: neither the list nor the session.
        assertEquals(emptyList<String>(), gestures.labels)
        settle()
        assertEquals(listOf("speak"), gestures.labels)
    }

    /**
     * Pixels of the screen [content] draws, settled with motion reduced so nothing loops, with
     * the pinch off and then on: the hints' wrappers move nothing at rest.
     */
    private fun restsTheSame(name: String, content: @Composable () -> Unit) {
        gestures = PinchGestures.Off
        rule.setContent { Pinchable(MotionSpec.Reduced) { content() } }
        // Past the scroll bar a new screen shows for a moment.
        settle(5_000)
        val off = rule.onRoot().captureToImage().asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false)
        gestures = PinchGestures(enabled = true, record = true)
        settle(600)
        assertEquals(1, gestures.labels.size)
        val on = rule.onRoot().captureToImage().asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false)
        if (!off.sameAs(on)) {
            // Both frames go next to the shots, for a look at what moved.
            val dir = java.io.File("build/outputs/pinch-rest").apply { mkdirs() }
            for ((tag, b) in listOf("off" to off, "on" to on)) {
                java.io.FileOutputStream(java.io.File(dir, "$name-$tag.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        }
        assertTrue("$name moved when the pinch turned on", off.sameAs(on))
    }

    @Test fun speakRestsTheSame() = restsTheSame("speak") {
        SessionView(idle, "49a5c1f2", SessionData.NOW, null, false, emptyList(), null, false, VoiceUi(), SessionActions())
    }

    @Test fun sendNowRestsTheSame() = restsTheSame("send-now") {
        SessionView(idle, "49a5c1f2", SessionData.NOW, null, false, emptyList(), null, false, VoiceUi(request = OrbRequest(false, null), hearing = Hearing.Listening("looks good")), SessionActions())
    }

    @Test fun theFleetCardRestsTheSame() = restsTheSame("fleet-card") {
        FleetView(ShotData.fleet, SessionData.NOW, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), SessionData.NOW, {}, {}, {})
    }

    @Test fun theSessionsButtonRestsTheSame() = restsTheSame("sessions-button") {
        CloneView("we-142", ShotData.fleet.clone("we-142"), true, dev.rmng.watch.wear.core.ChatUi(link = Link.LIVE), null, false, CloneActions())
    }

    @Test fun theWaitingCardRestsTheSame() = restsTheSame("waiting-card") {
        val asks = SessionData.busy.copy(id = "asks", title = "Fix login redirect", status = SessionStatus.WAITING)
        SessionsView(SessionsUi(listOf(SessionData.busy, asks)), "we-142", SessionData.NOW, onSession = {})
    }
}
