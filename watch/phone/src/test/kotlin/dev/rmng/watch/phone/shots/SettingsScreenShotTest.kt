package dev.rmng.watch.phone.shots

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import com.github.takahirom.roborazzi.captureRoboImage
import dev.rmng.watch.phone.SettingsScreen
import dev.rmng.watch.phone.SettingsUi
import dev.rmng.watch.phone.ui.LocalNow
import dev.rmng.watch.phone.ui.RmngTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The settings screen on a phone-sized dark screen, frame by frame: the main clock only moves
 * when a test advances it, so each PNG is one moment of an animation. The PNGs land in
 * build/outputs/roborazzi/settings.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = PHONE)
class SettingsScreenShotTest {
    @get:Rule
    val compose = createComposeRule()

    private var ui by mutableStateOf(Samples.connected)

    private fun show(initial: SettingsUi) {
        ui = initial
        compose.mainClock.autoAdvance = false
        compose.setContent { Screen(ui) }
    }

    private fun shot(name: String) {
        compose.onRoot().captureRoboImage("settings/$name.png")
    }

    /** Advances the clock to [ms] after the last mark and captures. */
    private fun frames(prefix: String, vararg ms: Long) {
        var at = 0L
        for (t in ms) {
            compose.mainClock.advanceTimeBy(t - at)
            at = t
            shot("${prefix}_${t.toString().padStart(4, '0')}ms")
        }
    }

    @Test
    fun connectedOpens() {
        show(Samples.connected)
        frames("connected_open", 16, 120, 280, 520, 900, 3000)
    }

    @Test
    fun anAttentionEventArrives() {
        show(Samples.connected)
        compose.mainClock.advanceTimeBy(3_000)
        ui = Samples.afterEvent
        frames("event", 16, 90, 200, 360, 600, 1000, 3000)
    }

    @Test
    fun reconnectingWithACachedFleet() {
        show(Samples.reconnecting)
        frames("reconnecting", 16, 300, 650, 3000)
    }

    @Test
    fun emptyBeforeSetup() {
        show(Samples.empty)
        frames("empty", 3000)
    }

    @Test
    fun testButtonMorphsIntoACheck() {
        show(Samples.testing.copy(test = null))
        compose.mainClock.advanceTimeBy(3_000)
        ui = Samples.testing
        frames("test_running", 120, 400, 800)
        ui = Samples.connected
        frames("test_ok", 16, 90, 180, 320, 600, 1200)
    }

    @Test
    fun testButtonMorphsIntoACross() {
        show(Samples.testing)
        compose.mainClock.advanceTimeBy(3_000)
        ui = Samples.reconnecting.copy(stream = Samples.connected.stream, nodes = Samples.watch)
        frames("test_fail", 16, 100, 200, 300, 600)
    }

    @Test
    fun lowerHalf() {
        show(Samples.connected)
        compose.mainClock.advanceTimeBy(3_000)
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText("Sync to watch").performScrollTo()
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(1_000)
        shot("connected_lower")
    }

    @Test
    @Config(qualifiers = TALL)
    fun wholeScreen() {
        show(Samples.connected)
        compose.mainClock.advanceTimeBy(3_000)
        shot("connected_full")
    }

    @Test
    @Config(qualifiers = TALL)
    fun wholeScreenEmpty() {
        show(Samples.empty)
        compose.mainClock.advanceTimeBy(3_000)
        shot("empty_full")
    }
}

@Composable
private fun Screen(ui: SettingsUi) {
    CompositionLocalProvider(LocalNow provides { Samples.NOW }) {
        RmngTheme(reduceMotion = false) {
            SettingsScreen(ui, Samples.NoActions)
        }
    }
}

/** A 411 x 914 dp phone at 420 dpi (Pixel 7 class), dark. */
private const val PHONE = "w411dp-h914dp-normal-long-notround-port-night-420dpi-keyshidden-nonav"

/** The same width, tall enough for the whole screen in one image. */
private const val TALL = "w411dp-h2200dp-normal-long-notround-port-night-420dpi-keyshidden-nonav"
