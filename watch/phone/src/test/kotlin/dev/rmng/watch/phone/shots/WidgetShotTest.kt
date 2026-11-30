package dev.rmng.watch.phone.shots

import android.appwidget.AppWidgetProviderInfo
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import androidx.activity.ComponentActivity
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.glance.appwidget.composeForPreview
import com.github.takahirom.roborazzi.captureRoboImage
import dev.rmng.watch.phone.FleetSnapshot
import dev.rmng.watch.phone.R
import dev.rmng.watch.phone.widget.FleetWidget
import dev.rmng.watch.phone.widget.FleetWidgetContent
import dev.rmng.watch.phone.widget.WidgetModel
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.WatchSummary
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The home screen widget as the launcher draws it: Glance's RemoteViews applied to a view on a
 * wallpaper-grey screen, at the 2 by 2, 4 by 2 and 3 by 3 sizes. The PNGs land in
 * build/outputs/roborazzi/widget.
 */
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h914dp-normal-long-notround-port-night-420dpi-keyshidden-nonav")
class WidgetShotTest {
    private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
    private val sample = WidgetModel.of(FleetSnapshot.of(Samples.summary, Samples.NOW - 4 * 60_000), configured = true) { "14:32" }

    /** Puts [views] on the screen at [size], with a margin of wallpaper, and captures it. */
    private fun shot(name: String, views: RemoteViews, size: DpSize) {
        val density = activity.resources.displayMetrics.density
        val wallpaper = FrameLayout(activity).apply { setBackgroundColor(WALLPAPER) }
        val margin = (16 * density).roundToInt()
        val widget = views.apply(activity, wallpaper)
        wallpaper.addView(
            widget,
            FrameLayout.LayoutParams((size.width.value * density).roundToInt(), (size.height.value * density).roundToInt())
                .apply { setMargins(margin, margin, margin, margin) },
        )
        activity.setContentView(wallpaper, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        wallpaper.captureRoboImage("widget/$name.png")
    }

    private fun compose(model: WidgetModel, size: DpSize): RemoteViews = runBlocking {
        GlanceRemoteViews().compose(activity, size) { FleetWidgetContent(model) }.remoteViews
    }

    @Test
    fun small() = shot("small_2x2", compose(sample, SMALL), SMALL)

    @Test
    fun wide() = shot("wide_4x2", compose(sample, WIDE), WIDE)

    @Test
    fun large() = shot("large_3x3", compose(sample, LARGE), LARGE)

    @Test
    fun largeAfterAnEvent() {
        val model = WidgetModel.of(FleetSnapshot.of(Samples.summaryAfter, Samples.NOW), configured = true) { "14:36" }
        shot("large_3x3_after_event", compose(model, LARGE), LARGE)
    }

    @Test
    fun aQuietFleet() {
        val quiet = WatchSummary(
            clones = listOf(
                CloneRow("a", "a", CloneState.WORKING),
                CloneRow("b", "b", CloneState.WORKING),
                CloneRow("c", "c", CloneState.IDLE),
            ),
        )
        val model = WidgetModel.of(FleetSnapshot.of(quiet, Samples.NOW), configured = true) { "Mon 9:05" }
        shot("wide_4x2_quiet", compose(model, WIDE), WIDE)
    }

    @Test
    fun aBigFleet() {
        val states = listOf(CloneState.WORKING, CloneState.IDLE, CloneState.WORKING, CloneState.OFFLINE, CloneState.WORKING, CloneState.UNKNOWN)
        val clones = List(36) { CloneRow("c$it", "c$it", states[it % states.size]) }
        val model = WidgetModel.of(
            FleetSnapshot.of(WatchSummary(attention = listOf("c1", "c7", "c13"), clones = clones), Samples.NOW),
            configured = true,
        ) { "14:32" }
        shot("large_3x3_36_clones", compose(model, LARGE), LARGE)
    }

    @Test
    fun notSetUp() {
        val model = WidgetModel.of(null, configured = false) { "x" }
        shot("small_2x2_not_set_up", compose(model, SMALL), SMALL)
    }

    @Test
    @Config(fontScale = 1.5f)
    fun smallAtALargeFontSize() = shot("small_2x2_font_1_5", compose(sample, SMALL), SMALL)

    @Test
    @Config(fontScale = 2f)
    fun wideAtTheLargestFontSize() = shot("wide_4x2_font_2", compose(sample, WIDE), WIDE)

    @Test
    @Config(fontScale = 2f)
    fun largeAtTheLargestFontSize() = shot("large_3x3_font_2", compose(sample, LARGE), LARGE)

    @Test
    fun thePickerPreviewOnAndroid15AndLater() {
        val views = runBlocking { FleetWidget().composeForPreview(activity, AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN) }
        shot("preview_generated_2x2", views, SMALL)
    }

    @Test
    fun thePickerPreviewBeforeAndroid15() {
        val density = activity.resources.displayMetrics.density
        val wallpaper = FrameLayout(activity).apply { setBackgroundColor(WALLPAPER) }
        val margin = (16 * density).roundToInt()
        val preview: View = LayoutInflater.from(activity).inflate(R.layout.widget_preview, wallpaper, false)
        val side = (SMALL.width.value * density).roundToInt()
        wallpaper.addView(preview, FrameLayout.LayoutParams(side, side).apply { setMargins(margin, margin, margin, margin) })
        activity.setContentView(wallpaper, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        wallpaper.captureRoboImage("widget/preview_layout_2x2.png")
        assertTrue(preview.width > 0)
    }

    private companion object {
        val SMALL = DpSize(130.dp, 130.dp)
        val WIDE = DpSize(260.dp, 120.dp)
        val LARGE = DpSize(200.dp, 220.dp)

        /** A muted blue grey, as a dark wallpaper behind the widget. */
        const val WALLPAPER = 0xFF2E3440.toInt()
    }
}
