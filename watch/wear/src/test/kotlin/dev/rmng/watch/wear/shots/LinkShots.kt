package dev.rmng.watch.wear.shots

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.ChatMessage
import dev.rmng.watch.shared.ChatRole
import dev.rmng.watch.shared.ChatSnapshot
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.core.ChatUi
import dev.rmng.watch.wear.core.Link
import dev.rmng.watch.wear.core.LinkNotice
import dev.rmng.watch.wear.data.FleetLive
import dev.rmng.watch.wear.net.LinkStatus
import dev.rmng.watch.wear.ui.CloneActions
import dev.rmng.watch.wear.ui.CloneView
import dev.rmng.watch.wear.ui.FleetView
import dev.rmng.watch.wear.ui.motion.ExpandOrigin
import dev.rmng.watch.wear.ui.motion.ExpandingOverlay
import dev.rmng.watch.wear.ui.motion.LocalExpandOrigin
import dev.rmng.watch.wear.ui.motion.coveredBy
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A deep link on the fleet: the clone growing out of its card with no tap, and the link notices. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class LinkShots {
    @get:Rule val rule = createComposeRule()

    private val now = 1_764_400_000_000L
    private val phone = LinkStatus.Phone("Pixel 10")

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    /** The fleet with [notice] over it. */
    private fun fleet(summary: WatchSummary?, notice: () -> LinkNotice?, live: FleetLive = FleetLive(Link.LIVE), status: LinkStatus = phone) {
        rule.setContent {
            Watch {
                FleetView(summary, now - 60_000, live, status, now, {}, {}, {}, notice = notice())
            }
        }
    }

    /** The phone's link names a clone this watch has not heard of. */
    @Test fun missingClone() {
        var notice by mutableStateOf<LinkNotice?>(null)
        fleet(ShotData.fleet, { notice })
        rule.mainClock.advanceTimeBy(1_600)
        notice = LinkNotice.Missing("we-999")
        rule.frames("link-missing", 16, 120, 400)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun missingCloneSmall() {
        fleet(ShotData.fleet, { LinkNotice.Missing("we-999") })
        rule.frames("link-missing-small", 1_600)
    }

    @Test fun waitingForTheFleet() {
        fleet(null, { LinkNotice.Waiting }, FleetLive(Link.CONNECTING))
        rule.frames("link-waiting", 600)
    }

    /** The notice stands clear of Retry. */
    @Test fun noFleetInTime() {
        fleet(null, { LinkNotice.NoFleet }, FleetLive(Link.RETRYING, "timeout"), LinkStatus.Direct("http://box.lan:9000", wifi = true))
        rule.frames("link-nofleet", 600)
    }

    /**
     * A link while the fleet is on screen: WearNav records a launch from the clone's card, as a
     * tap would, and the clone grows out of it.
     */
    @Test fun openFromCardWithNoTap() {
        // CloneShots' chat, so these frames compare with clone-open's tap.
        val chat = ChatUi(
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
        lateinit var origin: ExpandOrigin
        var open by mutableStateOf<String?>(null)
        rule.setContent {
            Watch {
                origin = remember { ExpandOrigin() }
                CompositionLocalProvider(LocalExpandOrigin provides origin) {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize().coveredBy(origin)) {
                            FleetView(ShotData.fleet, now, FleetLive(Link.LIVE), phone, now, { open = it }, {}, {})
                        }
                        open?.let { id ->
                            key(id) {
                                ExpandingOverlay(id, onClosed = { open = null }) { t ->
                                    CloneView(id, ShotData.fleet.clone(id), id in ShotData.fleet.attention, chat, null, false, CloneActions(), transform = t)
                                }
                            }
                        }
                    }
                }
            }
        }
        rule.mainClock.advanceTimeBy(1_600)
        rule.runOnUiThread {
            assertTrue("the card is laid out", origin.launchFromCard("we-142"))
            open = "we-142"
        }
        rule.frames("link-open", 16, 64, 128, 200, 280, 380, 520, 800)
    }
}
