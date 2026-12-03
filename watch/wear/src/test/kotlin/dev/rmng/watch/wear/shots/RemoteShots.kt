package dev.rmng.watch.wear.shots

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.core.ChatUi
import dev.rmng.watch.wear.core.DeskSwitch
import dev.rmng.watch.wear.core.Link
import dev.rmng.watch.wear.data.FleetLive
import dev.rmng.watch.wear.net.LinkStatus
import dev.rmng.watch.wear.ui.CloneActions
import dev.rmng.watch.wear.ui.CloneView
import dev.rmng.watch.wear.ui.FleetView
import dev.rmng.watch.wear.ui.RemoteView
import java.io.IOException
import kotlinx.coroutines.awaitCancellation
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The desk remote, and the buttons that open it: the fleet's Remote under its rows and the
 * clone screen's Remote at the end of its actions. The ambient remote is in [AmbientShots].
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class RemoteShots {
    @get:Rule val rule = createComposeRule()

    private val now = 1_764_400_000_000L
    private val desk = ShotData.fleet.copy(selected = "we-161")

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    private fun remote(summary: WatchSummary?, activate: suspend (String) -> Unit = {}) {
        rule.setContent { Watch { RemoteView(summary, activate, onClone = {}) } }
    }

    /** One crown event of [px]: 80 px is one clone on the 45 mm screen. */
    private fun turn(px: Float = 80f) {
        rule.onRoot().performRotaryScrollInput { rotateToScrollVertically(px) }
    }

    /** Opens on the desk's clone, a working one: "On desk" in green, its arc lit. */
    @Test fun onDesk() {
        remote(desk)
        rule.frames("remote", 16, 300, 1600)
    }

    /** A turn to the next clone: the card slides up and the arc moves. Then the rest and the switch. */
    @Test fun aTurn() {
        remote(desk) { awaitCancellation() }
        rule.mainClock.advanceTimeBy(1600)
        turn()
        rule.frames("remote-turn", 16, 80, 160, 300)
        rule.mainClock.advanceTimeBy(DeskSwitch.REST_MS)
        rule.frames("remote-switching", 100)
    }

    /** A clone that needs the operator, in rose, with the desk elsewhere. */
    @Test fun needsYou() {
        remote(desk)
        rule.mainClock.advanceTimeBy(1600)
        repeat(3) { turn(-80f) }
        rule.frames("remote-needs-you", 1000)
    }

    @Test fun failed() {
        remote(desk) { throw IOException("Phone not reachable") }
        rule.mainClock.advanceTimeBy(1600)
        turn()
        rule.mainClock.advanceTimeBy(DeskSwitch.REST_MS + 100)
        rule.frames("remote-failed", 400)
    }

    @Test fun loadingAndEmpty() {
        var summary by mutableStateOf<WatchSummary?>(null)
        rule.setContent { Watch { RemoteView(summary, activate = {}, onClone = {}) } }
        rule.frames("remote-loading", 400)
        summary = WatchSummary()
        rule.frames("remote-empty", 400)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun onDeskSmall() {
        remote(desk)
        rule.frames("remote-small", 1600)
    }

    /** The longest title, three lines on the 41 mm screen, with no desk selection. */
    @Config(qualifiers = Screens.SMALL)
    @Test fun longTitleSmall() {
        val long = desk.copy(
            selected = null,
            clones = desk.clones.map { if (it.id == "we-142") it.copy(title = "Fix the login redirect loop after the session cookie expires") else it },
        )
        remote(long)
        rule.frames("remote-long-small", 1600)
    }

    /** The fleet's end: Remote over Usage and Settings. */
    @Test fun fleetEnd() {
        rule.setContent {
            Watch {
                FleetView(ShotData.fleet, now - 60_000, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), now, {}, {}, {}, state = rememberTransformingLazyColumnState(initialAnchorItemIndex = 11))
            }
        }
        rule.frames("remote-fleet-end", 1600)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun fleetEndSmall() {
        rule.setContent {
            Watch {
                FleetView(ShotData.fleet, now - 60_000, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), now, {}, {}, {}, state = rememberTransformingLazyColumnState(initialAnchorItemIndex = 11))
            }
        }
        rule.frames("remote-fleet-end-small", 1600)
    }

    /** The clone screen's last action. */
    @Test fun cloneEnd() {
        rule.setContent {
            Watch {
                CloneView("we-161", ShotData.fleet.clone("we-161"), false, ChatUi(), null, false, CloneActions(), state = rememberTransformingLazyColumnState(initialAnchorItemIndex = 8))
            }
        }
        rule.frames("remote-clone-end", 1600)
    }
}
