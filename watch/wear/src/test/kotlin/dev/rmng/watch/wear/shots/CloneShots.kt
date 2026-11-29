package dev.rmng.watch.wear.shots

import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.ChatMessage
import dev.rmng.watch.shared.ChatRole
import dev.rmng.watch.shared.ChatSnapshot
import dev.rmng.watch.wear.core.ChatUi
import dev.rmng.watch.wear.core.Link
import dev.rmng.watch.wear.data.FleetLive
import dev.rmng.watch.wear.net.LinkStatus
import dev.rmng.watch.wear.ui.CloneActions
import dev.rmng.watch.wear.ui.CloneView
import dev.rmng.watch.wear.ui.FleetView
import dev.rmng.watch.wear.ui.motion.ExpandOrigin
import dev.rmng.watch.wear.ui.motion.ExpandingOverlay
import dev.rmng.watch.wear.ui.motion.LocalExpandOrigin
import dev.rmng.watch.wear.ui.motion.coveredBy
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class CloneShots {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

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

    /** The fleet destination of WearNav, with the clone overlay, on fake data. */
    private fun fleetWithOverlay() {
        rule.setContent {
            Watch {
                val origin = remember { ExpandOrigin() }
                var open by remember { mutableStateOf<String?>(null) }
                CompositionLocalProvider(LocalExpandOrigin provides origin) {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize().coveredBy(origin)) {
                            FleetView(ShotData.fleet, now, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), now, { open = it }, {}, {}, covered = false)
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
        rule.mainClock.advanceTimeBy(1600)
    }

    @Test fun openFromCard() {
        fleetWithOverlay()
        rule.onNodeWithText("Fix login redirect").performClick()
        rule.frames("clone-open", 16, 64, 128, 200, 280, 380, 520, 800)
    }

    @Test fun predictiveBackCollapsesIntoTheCard() {
        fleetWithOverlay()
        rule.onNodeWithText("Fix login redirect").performClick()
        rule.mainClock.advanceTimeBy(900)
        val back = rule.activity.onBackPressedDispatcher
        rule.runOnUiThread { back.dispatchOnBackStarted(BackEventCompat(10f, 200f, 0f, BackEventCompat.EDGE_LEFT)) }
        rule.runOnUiThread { back.dispatchOnBackProgressed(BackEventCompat(80f, 200f, 0.5f, BackEventCompat.EDGE_LEFT)) }
        rule.frames("clone-back-drag", 32)
        rule.runOnUiThread { back.dispatchOnBackProgressed(BackEventCompat(160f, 200f, 1f, BackEventCompat.EDGE_LEFT)) }
        rule.frames("clone-back-drag-full", 32)
        rule.runOnUiThread { back.onBackPressed() }
        rule.frames("clone-back", 16, 90, 180, 280, 400)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun openFromCardSmall() {
        fleetWithOverlay()
        rule.onNodeWithText("Fix login redirect").performClick()
        rule.frames("clone-open-small", 128, 800)
    }

    @Test fun workingClone() {
        rule.setContent {
            Watch { CloneView("we-161", ShotData.fleet.clone("we-161"), false, chat, null, false, CloneActions()) }
        }
        rule.frames("clone-working", 400, 800)
    }

    @Test fun attentionCloneWithNotice() {
        rule.setContent {
            Watch { CloneView("we-142", ShotData.fleet.clone("we-142"), true, ChatUi(link = Link.LIVE), "Sent to the host agent", false, CloneActions()) }
        }
        rule.frames("clone-attention", 600)
    }
}
