package dev.rmng.watch.wear.shots

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.SendVia
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.wear.core.SendFailure
import dev.rmng.watch.wear.tile.QuickSendScreen
import dev.rmng.watch.wear.tile.QuickStage
import dev.rmng.watch.wear.ui.theme.RmngTheme
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The tile's Continue screen through its countdown, the delivery and the failures. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class QuickSendShots {
    @get:Rule val rule = createComposeRule()

    private val session = AgentSession("49a5c1f2", Agent.CLAUDE, title = "Fix the login redirect loop", status = SessionStatus.IDLE, send = SendVia.TMUX)

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    private fun show(stage: () -> QuickStage) {
        rule.setContent {
            RmngTheme { QuickSendScreen(stage(), "Fix login redirect", {}, {}, {}, {}) }
        }
    }

    @Test fun finding() {
        show { QuickStage.Finding }
        rule.frames("quick-finding", 16, 200, 800)
    }

    @Test fun countdown() {
        show { QuickStage.Counting(session) }
        rule.frames("quick-count", 16, 300, 1000, 1700, 2900)
    }

    /** The countdown ends, the comet takes over, the reply lands and the ring closes. */
    @Test fun sent() {
        var stage by mutableStateOf<QuickStage>(QuickStage.Counting(session))
        show { stage }
        rule.mainClock.advanceTimeBy(3_000)
        stage = QuickStage.Sending(session)
        rule.frames("quick-sending", 16, 400)
        stage = QuickStage.Sent(session, SendVia.TMUX)
        rule.frames("quick-sent", 16, 120, 300, 700, 1300)
    }

    @Test fun failed() {
        var stage by mutableStateOf<QuickStage>(QuickStage.Sending(session))
        show { stage }
        rule.mainClock.advanceTimeBy(600)
        stage = QuickStage.Failed(session, SendFailure(false, "The session has a dialog open (input needed)"))
        rule.frames("quick-failed", 16, 140, 600)
    }

    @Test fun maybeSent() {
        var stage by mutableStateOf<QuickStage>(QuickStage.Sending(session))
        show { stage }
        rule.mainClock.advanceTimeBy(600)
        stage = QuickStage.Failed(session, SendFailure(true, "The server did not answer in time"))
        rule.frames("quick-maybe", 600)
    }

    /** Undo: the ring runs out fast and the screen fades. */
    @Test fun undone() {
        var stage by mutableStateOf<QuickStage>(QuickStage.Counting(session))
        show { stage }
        rule.mainClock.advanceTimeBy(1_200)
        stage = QuickStage.Undone
        rule.frames("quick-undo", 16, 100, 220)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun small() {
        show { QuickStage.Counting(session) }
        rule.frames("quick-small", 1000)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun smallFailed() {
        show { QuickStage.Failed(null, SendFailure(false, "Unable to resolve host \"box.tail1234.ts.net\"")) }
        rule.frames("quick-small-failed", 600)
    }

    /** "Remove animations": the ring steps down whole seconds, the comet holds still. */
    @Test fun reducedMotion() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        android.provider.Settings.Global.putFloat(app.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        show { QuickStage.Counting(session) }
        rule.frames("quick-reduced", 16, 1300)
    }
}
