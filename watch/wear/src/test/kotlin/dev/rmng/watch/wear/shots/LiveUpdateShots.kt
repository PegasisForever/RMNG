package dev.rmng.watch.wear.shots

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.rmng.watch.wear.ui.LiveUpdateAskDialog
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The question at the first send without the notification permission. It is a dialog window. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class LiveUpdateShots {
    @get:Rule val rule = createComposeRule()

    private fun ask(name: String) {
        rule.mainClock.autoAdvance = false
        rule.setContent { Watch { LiveUpdateAskDialog(visible = true, onAllow = {}, onNotNow = {}) } }
        rule.mainClock.advanceTimeBy(1_500)
        captureScreenRoboImage("$SHOT_DIR/$name.png", RoborazziOptions(recordOptions = RoborazziOptions.RecordOptions(applyDeviceCrop = true)))
    }

    @Test fun ask() = ask("live-update-ask")

    @Config(qualifiers = Screens.SMALL)
    @Test fun askSmall() = ask("live-update-ask-small")
}
