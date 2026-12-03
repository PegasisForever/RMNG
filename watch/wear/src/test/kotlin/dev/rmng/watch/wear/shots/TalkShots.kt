package dev.rmng.watch.wear.shots

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.wear.talk.Caption
import dev.rmng.watch.wear.talk.Countdown
import dev.rmng.watch.wear.talk.Proposal
import dev.rmng.watch.wear.talk.ProposalKind
import dev.rmng.watch.wear.talk.TalkFailure
import dev.rmng.watch.wear.talk.TalkPhase
import dev.rmng.watch.wear.talk.TalkTarget
import dev.rmng.watch.wear.talk.TalkUi
import dev.rmng.watch.wear.talk.Turn
import dev.rmng.watch.wear.ui.FakeAmbientModeManager
import dev.rmng.watch.wear.ui.TalkActions
import dev.rmng.watch.wear.ui.TalkView
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A Talk call about the waiting "Fix login redirect" session. */
object TalkData {
    val session: AgentSession = (SessionData.waiting as dev.rmng.watch.shared.SessionEvent.Session).session
    val target = TalkTarget("we-142", session.id, session.displayTitle)

    val captions = listOf(
        Caption(1, false, "It wants to know which session store the redirect fix should use. There are three options: keep the cookie store, move to the server store, or something else."),
        Caption(2, true, "What does the server store change?"),
        Caption(3, false, "Logins survive a restart, and the cookie gets smaller. It needs the Redis connection the app already has."),
    )

    val answer = Proposal(
        id = "p1", kind = ProposalKind.ANSWER, callId = "call1", stateKey = "k", createdAtMs = 0,
        effect = "", card = "Answer 2. Move to the server store", option = 2,
    )

    val forcePush = Proposal(
        id = "p2", kind = ProposalKind.APPROVE, callId = "call2", stateKey = "k", createdAtMs = 0,
        effect = "", card = "Allow Bash", tapOnly = true,
    )

    val live = TalkUi(target, phase = TalkPhase.LIVE, captions = captions)
}

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class TalkShots {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var ui by mutableStateOf(TalkUi(TalkData.target))
    private var level by mutableFloatStateOf(0f)
    private val ambient = FakeAmbientModeManager()

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    private fun show(start: TalkUi) {
        ui = start
        rule.setContent {
            Watch(ambient) {
                TalkView(ui = ui, session = TalkData.session, level = { level }, actions = TalkActions())
            }
        }
    }

    @Test fun connecting() {
        show(TalkUi(TalkData.target, phase = TalkPhase.STARTING))
        rule.frames("talk-starting", 0, 400)
        ui = ui.copy(phase = TalkPhase.CONNECTING)
        rule.frames("talk-connecting", 16, 800)
    }

    @Test fun listening() {
        show(TalkUi(TalkData.target, phase = TalkPhase.LIVE))
        rule.frames("talk-listening", 600)
    }

    /** The operator talks: the orb is green and follows the mic, their words show as they come. */
    @Test fun operatorTalks() {
        level = 0.5f
        show(TalkData.live.copy(turn = Turn.OPERATOR, interim = "so which one is faster to"))
        rule.frames("talk-operator", 600)
    }

    /** Gemini talks: the orb is grey and follows its voice, its words in the captions. */
    @Test fun geminiTalks() {
        level = 0.6f
        show(TalkData.live.copy(turn = Turn.MODEL))
        rule.frames("talk-gemini", 600)
    }

    @Test fun card() {
        show(TalkData.live)
        rule.frames("talk-card-before", 400)
        ui = ui.copy(card = TalkData.answer, turn = Turn.MODEL)
        rule.frames("talk-card", 16, 120, 400)
    }

    @Test fun countdown() {
        show(TalkData.live.copy(card = TalkData.answer))
        rule.mainClock.advanceTimeBy(600)
        ui = ui.copy(countdown = Countdown("p1", 0, 2_000))
        rule.frames("talk-countdown", 16, 500, 1000, 1900)
    }

    @Test fun tapOnly() {
        show(TalkData.live.copy(card = TalkData.forcePush))
        rule.frames("talk-taponly", 600)
    }

    @Test fun reconnecting() {
        show(TalkData.live.copy(phase = TalkPhase.RECONNECTING))
        rule.frames("talk-reconnecting", 16, 600)
        ui = ui.copy(phase = TalkPhase.LIVE, slow = true)
        rule.frames("talk-slow", 600)
    }

    @Test fun noKey() {
        show(TalkUi(TalkData.target, phase = TalkPhase.FAILED, failure = TalkFailure("Set up Vertex AI in RMNG Settings", "No Vertex AI service account is set", retry = false)))
        rule.frames("talk-error-key", 600)
    }

    @Test fun micBusy() {
        show(TalkUi(TalkData.target, phase = TalkPhase.FAILED, failure = TalkFailure("Microphone unavailable", "the microphone is busy", retry = true)))
        rule.frames("talk-error-mic", 600)
    }

    @Test fun connectionLost() {
        show(TalkUi(TalkData.target, phase = TalkPhase.FAILED, failure = TalkFailure("Vertex AI unreachable", "Vertex AI refused the setup (403): Permission 'aiplatform.endpoints.predict' denied.", retry = true)))
        rule.frames("talk-error-vertex", 600)
    }

    @Test fun ambientCall() = cycle("talk-ambient", TalkData.live.copy(turn = Turn.MODEL))

    @Test fun ambientCard() = cycle("talk-ambient-card", TalkData.live.copy(card = TalkData.answer))

    @Config(qualifiers = Screens.SMALL)
    @Test fun small() {
        level = 0.5f
        show(TalkData.live.copy(turn = Turn.MODEL))
        rule.frames("talk-small-gemini", 600)
        ui = ui.copy(card = TalkData.answer)
        rule.frames("talk-small-card", 400)
        ui = ui.copy(countdown = Countdown("p1", 0, 2_000))
        rule.frames("talk-small-countdown", 1000)
        ui = TalkData.live.copy(card = TalkData.forcePush)
        rule.frames("talk-small-taponly", 400)
        ui = TalkUi(TalkData.target, phase = TalkPhase.FAILED, failure = TalkFailure("Vertex AI unreachable", "Google refused the service account (400): invalid_grant", retry = true))
        rule.frames("talk-small-error", 400)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun ambientSmall() = cycle("talk-small-ambient", TalkData.live.copy(card = TalkData.answer))

    /** [start] settled, then dimmed (checked for its lit share), then waking. */
    private fun cycle(name: String, start: TalkUi) {
        show(start)
        rule.mainClock.advanceTimeBy(800)
        rule.shot("$name-0interactive")
        ambient.enter()
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(32)
        rule.shot(name)
        val lit = litShare(rule.onRoot().captureToImage().toPixelMap().let { map ->
            IntArray(map.width * map.height) { i ->
                val c = map[i % map.width, i / map.width]
                luma(c.red, c.green, c.blue)
            } to map.width
        })
        println("LIT $name ambient $lit")
        assertTrue("$name lights ${"%.1f".format(lit * 100)}% of the screen", lit <= MAX_LIT)
        ambient.exit()
        rule.frames("$name-wake", 16, 400)
    }
}
