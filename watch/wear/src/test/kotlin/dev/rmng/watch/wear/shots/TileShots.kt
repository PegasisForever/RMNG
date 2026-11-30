package dev.rmng.watch.wear.shots

import android.app.Activity
import android.content.Intent
import android.os.Looper
import android.widget.TextView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.protolayout.DeviceParametersBuilders
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.material3.materialScope
import androidx.wear.tiles.renderer.TileRenderer
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.DeepLink
import dev.rmng.watch.wear.MainActivity
import dev.rmng.watch.wear.core.GlanceModel
import dev.rmng.watch.wear.tile.BUTTON_ID
import dev.rmng.watch.wear.tile.ContinueKey
import dev.rmng.watch.wear.tile.MAIN_ID
import dev.rmng.watch.wear.tile.QuickSendActivity
import dev.rmng.watch.wear.tile.TileTargets
import dev.rmng.watch.wear.tile.fleetTile
import dev.rmng.watch.wear.tile.tileActions
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The tile rendered by the real protolayout renderer, frame by frame through its sweep, on
 * both screens and at a larger font scale. The renderer here does not apply Roboto Flex's
 * weight and width settings: these shots check the layout, not the type.
 *
 * The renderer reads the age line's platform time from the real clock, so each shot saves its
 * summary a fixed time before now, half a minute clear of the next whole minute.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class TileShots {
    private lateinit var activity: Activity
    private lateinit var root: FrameLayout

    private fun render(
        name: String?,
        summary: WatchSummary?,
        framesMs: List<Long>,
        sizeDp: Int = 227,
        density: Float = 2f,
        fontScale: Float = 1f,
        ageMs: Long? = FRESH_MS,
    ) {
        RuntimeEnvironment.setFontScale(fontScale)
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        root = FrameLayout(activity)
        root.setBackgroundColor(0xFF000000.toInt())
        activity.setContentView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val device = DeviceParametersBuilders.DeviceParameters.Builder()
            .setScreenWidthDp(sizeDp)
            .setScreenHeightDp(sizeDp)
            .setScreenDensity(density)
            // Material 3 sizes its numerals and the edge button label in dp, divided by the
            // font scale: left at 0, those texts come out infinitely large and draw nothing.
            .setFontScale(fontScale)
            .setScreenShape(DeviceParametersBuilders.SCREEN_SHAPE_ROUND)
            .setDevicePlatform(DeviceParametersBuilders.DEVICE_PLATFORM_WEAR_OS)
            .setRendererSchemaVersion(androidx.wear.protolayout.expression.VersionBuilders.VersionInfo.Builder().setMajor(1).setMinor(500).build())
            .build()
        val now = System.currentTimeMillis()
        val targets = TileTargets.of(summary)
        val element = materialScope(activity, device, allowDynamicTheme = false) {
            fleetTile(GlanceModel.of(summary), targets, tileActions(activity, targets), ageMs?.let { now - it }, now)
        }
        val layout = LayoutElementBuilders.Layout.Builder().setRoot(element).build()
        val renderer = TileRenderer(activity, ContextCompat.getMainExecutor(activity)) { }
        val future = renderer.inflateAsync(layout, ResourceBuilders.Resources.Builder().setVersion("1").build(), root)
        val looper = shadowOf(Looper.getMainLooper())
        looper.idle()
        future.get()
        var t = 0L
        for (ms in framesMs) {
            looper.idleFor(Duration.ofMillis(ms - t))
            t = ms
            if (name != null) {
                root.captureRoboImage(
                    "$SHOT_DIR/$name-${ms}ms.png",
                    roborazziOptions = RoborazziOptions(recordOptions = RoborazziOptions.RecordOptions(applyDeviceCrop = true)),
                )
            }
        }
    }

    @Test fun fleetTile() {
        render("tile", ShotData.fleet, listOf(16, 200, 400, 700, 1400))
    }

    @Test fun tileNoData() {
        render("tile-empty", null, listOf(1400), ageMs = null)
    }

    /** Nothing needs the operator: a grey zero, and Open in place of Continue. */
    @Test fun tileCalm() {
        render("tile-calm", ShotData.fleet.copy(attention = emptyList()), listOf(1400), ageMs = 20_000)
    }

    /** Nothing stored for 47 minutes: the age line is amber. */
    @Test fun tileStale() {
        render("tile-stale", ShotData.fleet, listOf(1400), ageMs = 47 * MIN + 30_000)
    }

    /** Text 24% larger than the default: the counts line no longer fits on one line. */
    @Test fun fleetTileLargeFont() {
        render("tile-font124", ShotData.fleet, listOf(1400), fontScale = LARGE_FONT)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun fleetTileSmall() {
        render("tile-small", ShotData.fleet, listOf(1400), sizeDp = 192, density = 2.125f)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun fleetTileSmallLargeFont() {
        render("tile-small-font124", ShotData.fleet, listOf(1400), sizeDp = 192, density = 2.125f, fontScale = LARGE_FONT)
    }

    /** The renderer evaluates the age line against the real clock: it shows the minutes, not the fallback. */
    @Test fun theAgeLineShowsTheMinutesSinceTheSave() {
        render(null, ShotData.fleet, listOf(1400))
        assertTrue(texts().toString(), "4m ago" in texts())
    }

    // --- Taps ---

    /** The clickable view the renderer tagged with [id]. */
    private fun clickable(id: String): View {
        fun find(v: View): View? {
            if (v.getTag(androidx.wear.protolayout.renderer.R.id.clickable_id_tag) == id && v.hasOnClickListeners()) return v
            if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
            return null
        }
        return checkNotNull(find(root)) { "no clickable $id" }
    }

    private fun texts(): List<String> {
        val out = ArrayList<String>()
        fun walk(v: View) {
            if (v is TextView) out += v.text.toString()
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return out
    }

    private fun tap(id: String): Intent {
        clickable(id).performClick()
        return checkNotNull(shadowOf(activity).nextStartedActivity) { "$id started nothing" }
    }

    /** Two need you: the tile opens the first as the app orders them, Continue answers the first shown. */
    @Test fun withTwoThatNeedYouTheTileOpensTheFirstAndContinueAnswersIt() {
        render(null, ShotData.fleet, listOf(1400))
        val main = tap(MAIN_ID)
        assertEquals(MainActivity::class.java.name, main.component?.className)
        assertEquals(DeepLink.Target.Attention, DeepLink.target(main))
        val button = tap(BUTTON_ID)
        assertEquals(QuickSendActivity::class.java.name, button.component?.className)
        assertEquals("we-142", button.getStringExtra(DeepLink.EXTRA_CLONE_ID))
        // The install's key, so the Continue screen knows the tap came from the tile.
        assertTrue(ContinueKey.matches(activity, button.getStringExtra(ContinueKey.EXTRA)))
        assertTrue("Continue" in texts())
    }

    @Test fun withOneThatNeedsYouTheTileOpensThatClone() {
        render(null, ShotData.fleet.copy(attention = listOf("we-155")), listOf(1400))
        assertEquals(DeepLink.Target.Clone("we-155", openWaiting = false), DeepLink.target(tap(MAIN_ID)))
        assertEquals("we-155", tap(BUTTON_ID).getStringExtra(DeepLink.EXTRA_CLONE_ID))
    }

    /** we-142 has one waiting session: the tap opens it too, as the complication's does. */
    @Test fun withOneThatWaitsTheTileOpensItsWaitingSession() {
        render(null, ShotData.fleet.copy(attention = listOf("we-142")), listOf(1400))
        assertEquals(DeepLink.Target.Clone("we-142", openWaiting = true), DeepLink.target(tap(MAIN_ID)))
    }

    @Test fun withNoneTheTileAndOpenOpenTheFleet() {
        render(null, ShotData.fleet.copy(attention = emptyList()), listOf(1400))
        val main = tap(MAIN_ID)
        assertEquals(MainActivity::class.java.name, main.component?.className)
        assertNull(DeepLink.target(main))
        assertNull(DeepLink.target(tap(BUTTON_ID)))
        assertTrue("Open" in texts())
    }

    private companion object {
        const val LARGE_FONT = 1.24f
        const val MIN = 60_000L

        /** "4m ago". */
        const val FRESH_MS = 4 * MIN + 30_000
    }
}
