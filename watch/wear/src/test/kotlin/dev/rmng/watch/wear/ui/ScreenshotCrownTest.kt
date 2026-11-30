package dev.rmng.watch.wear.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.compose.material3.AppScaffold
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.io.Haptics
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.ui.motion.HapticChoreographer
import dev.rmng.watch.wear.ui.theme.RmngTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The crown on the screenshot: a tick at each zoom step and one bump at a limit, through the
 * crown haptics card lists use. Robolectric plays no haptics: the tests record what the screen
 * asks to play.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class ScreenshotCrownTest {
    @get:Rule val rule = createComposeRule()

    private class Recorder : CrownFeedback {
        var items = 0
        val limits = mutableListOf<Boolean>()

        override fun item(deviceId: Int) {
            items++
        }

        override fun limit(deviceId: Int, atStart: Boolean) {
            limits += atStart
        }
    }

    private val feedback = Recorder()
    private val played = mutableListOf<Haptic>()

    /** The screenshot of a 912 x 570 desktop, the Haptics setting [on]. */
    private fun show(on: Boolean = true) {
        val image = Bitmap.createBitmap(912, 570, Bitmap.Config.ARGB_8888).asImageBitmap()
        val haptics = HapticChoreographer(Haptics.recording({ on }) { played += it })
        rule.mainClock.autoAdvance = false
        rule.setContent {
            RmngTheme(haptics, crownTicks = on, crownFeedback = feedback) {
                AppScaffold { ScreenshotView("we-142", ShotUi(image), onRefresh = {}) }
            }
        }
        rule.mainClock.advanceTimeBy(100)
    }

    /** One crown event of [px] (positive zooms in by 1 + px / 400), then a frame. */
    private fun crown(px: Float) {
        rule.onRoot().performRotaryScrollInput { rotateToScrollVertically(px) }
        rule.mainClock.advanceTimeBy(16)
    }

    /** Zooms in from 1x by 1.25x per event: 1.6x, 2.4x, 3.1x, 4.8x and 6x cross a step each, then 7.5x pushes past 6x. */
    private fun zoomToTheEnd() {
        repeat(9) { crown(100f) }
    }

    @Test fun theCrownTicksEachZoomStepAndBumpsOnceAtTheEnd() {
        show()
        zoomToTheEnd()
        assertEquals(5, feedback.items)
        assertEquals(listOf(false), feedback.limits)
        assertEquals(emptyList<Haptic>(), played)

        // The zoom springs back inside its limit. Turning out from 6x crosses steps again.
        rule.mainClock.advanceTimeBy(1_000)
        crown(-100f)
        assertEquals(6, feedback.items)
        repeat(8) { crown(-100f) }
        assertEquals(listOf(false, true), feedback.limits)
    }

    @Test fun noZoomTicksWithHapticsOff() {
        show(on = false)
        zoomToTheEnd()
        assertEquals(0, feedback.items)
        assertEquals(emptyList<Boolean>(), feedback.limits)
        assertEquals(emptyList<Haptic>(), played)
    }

    /** Before API 36 the system's crown haptics are out of reach: each step plays the app's tick. */
    @Config(sdk = [35])
    @Test fun beforeApi36EachStepTicks() {
        show()
        zoomToTheEnd()
        assertEquals(0, feedback.items)
        assertEquals(List(5) { Haptic.TICK }, played)
    }
}
