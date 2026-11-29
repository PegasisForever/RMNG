package dev.rmng.watch.wear.shots

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.HostAgentState
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.core.Link
import dev.rmng.watch.wear.data.FleetLive
import dev.rmng.watch.wear.net.LinkStatus
import dev.rmng.watch.wear.ui.FleetView
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class FleetShots {
    @get:Rule val rule = createComposeRule()

    private val now = 1_764_400_000_000L
    private val phone = LinkStatus.Phone("Pixel 10")

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    private fun fleet(summary: () -> WatchSummary?, live: FleetLive = FleetLive(Link.LIVE), status: LinkStatus = phone) {
        rule.setContent {
            Watch { FleetView(summary(), now - 60_000, live, status, now, {}, {}, {}) }
        }
    }

    @Test fun entry() {
        fleet({ ShotData.fleet })
        rule.frames("fleet-entry", 16, 120, 260, 420, 700, 1100, 1500)
    }

    @Test fun attentionArrives() {
        var summary by mutableStateOf(ShotData.fleet)
        fleet({ summary })
        rule.mainClock.advanceTimeBy(1600)
        rule.shot("fleet-alert-0before")
        summary = ShotData.fleetAlert
        rule.frames("fleet-alert", 16, 110, 230, 330, 480, 700, 1000, 1500, 2200)
    }

    /** A visible row changes state: the color wipes from its dot, then it moves down. */
    @Test fun rowWipesThenMoves() {
        var summary by mutableStateOf(ShotData.fleet)
        fleet({ summary })
        rule.mainClock.advanceTimeBy(1600)
        summary = ShotData.fleet.copy(
            attention = listOf("we-155"),
            clones = ShotData.clones.map {
                if (it.id == "we-142") it.copy(state = CloneState.WORKING, unread = false, host = HostAgentState(true, "⚙ Read auth.rs")) else it
            },
        )
        rule.frames("fleet-wipe", 32, 64, 96, 140, 200, 260, 340, 460, 700)
    }

    @Test fun crownHighlight() {
        fleet({ ShotData.fleet })
        rule.mainClock.advanceTimeBy(1600)
        rule.onNode(hasScrollAction()).performTouchInput { swipeUp(durationMillis = 300) }
        rule.frames("fleet-scroll", 16, 200, 500, 900)
    }

    @Test fun loading() {
        fleet({ null }, FleetLive(Link.CONNECTING), phone)
        rule.frames("fleet-loading", 16, 330, 650, 980)
    }

    @Test fun unreachable() {
        fleet({ null }, FleetLive(Link.RETRYING, "timeout"), LinkStatus.Direct("http://box.lan:9000", wifi = true))
        rule.frames("fleet-unreachable", 16, 600)
    }

    @Test fun staleAndUnreachable() {
        fleet({ ShotData.fleet }, FleetLive(Link.RETRYING, "HTTP 502"), phone)
        rule.frames("fleet-stale", 1600)
    }

    /** "Remove animations": no comet, no breathing, rows and ring appear with short fades. */
    @Test fun reducedMotion() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        android.provider.Settings.Global.putFloat(app.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        fleet({ ShotData.fleet })
        rule.frames("fleet-reduced", 16, 200)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun small() {
        fleet({ ShotData.fleet })
        rule.frames("fleet-small", 1600)
    }
}
