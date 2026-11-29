package dev.rmng.watch.wear.shots

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.DeviceParametersBuilders
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.material3.materialScope
import androidx.wear.tiles.renderer.TileRenderer
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.rmng.watch.wear.core.GlanceModel
import dev.rmng.watch.wear.tile.fleetTile
import java.time.Duration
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
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class TileShots {
    private fun render(name: String, glance: GlanceModel, framesMs: List<Long>, sizeDp: Int = 227, density: Float = 2f, fontScale: Float = 1f) {
        RuntimeEnvironment.setFontScale(fontScale)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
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
        val open = ModifiersBuilders.Clickable.Builder().setId("open").setOnClick(ActionBuilders.LoadAction.Builder().build()).build()
        val element = materialScope(activity, device, allowDynamicTheme = false) { fleetTile(glance, open) }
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
            root.captureRoboImage(
                "$SHOT_DIR/$name-${ms}ms.png",
                roborazziOptions = RoborazziOptions(recordOptions = RoborazziOptions.RecordOptions(applyDeviceCrop = true)),
            )
        }
    }

    @Test fun fleetTile() {
        val g = GlanceModel.of(ShotData.fleet)
        render("tile", g, listOf(16, 200, 400, 700, 1400))
    }

    @Test fun tileNoData() {
        render("tile-empty", GlanceModel.EMPTY, listOf(1400))
    }

    /** Text 24% larger than the default: the counts line no longer fits on one line. */
    @Test fun fleetTileLargeFont() {
        render("tile-font124", GlanceModel.of(ShotData.fleet), listOf(1400), fontScale = LARGE_FONT)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun fleetTileSmall() {
        render("tile-small", GlanceModel.of(ShotData.fleet), listOf(1400), sizeDp = 192, density = 2.125f)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun fleetTileSmallLargeFont() {
        render("tile-small-font124", GlanceModel.of(ShotData.fleet), listOf(1400), sizeDp = 192, density = 2.125f, fontScale = LARGE_FONT)
    }

    private fun View.unused() = Unit

    private companion object {
        const val LARGE_FONT = 1.24f
    }
}
