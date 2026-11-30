package dev.rmng.watch.wear.shots

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.wear.face.FaceState
import dev.rmng.watch.wear.face.FaceState.Working.Step
import dev.rmng.watch.wear.ui.ListScreen
import dev.rmng.watch.wear.ui.Title
import dev.rmng.watch.wear.ui.faceItems
import dev.rmng.watch.wear.ui.motion.ProvideLiveClock
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Settings watch face entry in each install state, and its install-to-done motion. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class FaceEntryShots {
    @get:Rule val rule = createComposeRule()

    private var state by mutableStateOf<FaceState>(FaceState.Ready)

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    private fun show(first: FaceState) {
        state = first
        rule.setContent {
            Watch {
                ProvideLiveClock {
                    ListScreen { spec ->
                        item { Title("Settings", spec) }
                        faceItems(state, spec) {}
                    }
                }
            }
        }
        rule.mainClock.advanceTimeBy(1_200)
    }

    private fun still(name: String, s: FaceState) {
        show(s)
        rule.shot("face-entry-$name")
    }

    @Test fun ready() = still("ready", FaceState.Ready)

    @Test fun installing() = still("installing", FaceState.Working(Step.ADDING))

    @Test fun installed() = still("installed", FaceState.Installed(active = true, canActivate = false))

    @Test fun installedNotActive() = still("installed-pick", FaceState.Installed(active = false, canActivate = false))

    @Test fun needsPermission() = still("permission", FaceState.NeedsPermission(canAsk = false))

    @Test fun noSlot() = still("no-slot", FaceState.NoSlot)

    @Test fun failed() = still("failed", FaceState.Failed("The watch refused the face's token"))

    @Config(qualifiers = Screens.SMALL)
    @Test fun installedNotActiveSmall() = still("installed-pick-small", FaceState.Installed(active = false, canActivate = false))

    /** Setting the face active ends: the ring winds into place, thickens, and the check draws. */
    @Test fun activatingToInstalled() {
        show(FaceState.Working(Step.ACTIVATING))
        state = FaceState.Installed(active = true, canActivate = false)
        rule.frames("face-entry-done", 16, 64, 120, 240, 600)
    }
}
