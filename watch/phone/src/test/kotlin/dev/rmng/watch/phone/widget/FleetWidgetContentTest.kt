package dev.rmng.watch.phone.widget

import android.app.Application
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.testing.unit.runGlanceAppWidgetUnitTest
import androidx.glance.testing.unit.assertHasStartActivityClickAction
import androidx.glance.testing.unit.hasContentDescription
import androidx.glance.testing.unit.hasText
import androidx.glance.testing.unit.hasTextEqualTo
import dev.rmng.watch.phone.FleetSnapshot
import dev.rmng.watch.phone.MainActivity
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.WatchSummary
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The widget's content at each size, as Glance composes it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h914dp-night-420dpi")
class FleetWidgetContentTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val sample = WidgetModel.of(FleetSnapshot.of(Sample.summary, 1L), configured = true) { "14:32" }

    private fun show(size: DpSize, model: WidgetModel, check: androidx.glance.appwidget.testing.unit.GlanceAppWidgetUnitTest.() -> Unit) =
        runGlanceAppWidgetUnitTest {
            setContext(app)
            setAppWidgetSize(size)
            provideComposable { FleetWidgetContent(model) }
            check()
        }

    @Test
    fun smallShowsTheCountInsideTheRingAndTheTime() = show(DpSize(130.dp, 130.dp), sample) {
        onNode(hasTextEqualTo("2")).assertExists()
        onNode(hasTextEqualTo("need you")).assertExists()
        onNode(hasTextEqualTo("as of 14:32")).assertExists()
        onNode(hasText("working")).assertDoesNotExist()
    }

    @Test
    fun wideListsTheCountsBesideTheRing() = show(DpSize(260.dp, 120.dp), sample) {
        onNode(hasTextEqualTo("2")).assertExists()
        onNode(hasTextEqualTo("4")).assertExists()
        onNode(hasTextEqualTo(" working")).assertExists()
        onNode(hasTextEqualTo("3")).assertExists()
        onNode(hasTextEqualTo(" idle")).assertExists()
        onNode(hasTextEqualTo(" offline")).assertExists()
        onNode(hasTextEqualTo("as of 14:32")).assertExists()
        onNode(hasTextEqualTo(" · ")).assertDoesNotExist()
    }

    @Test
    fun largeHasTheCountsLineUnderTheRing() = show(DpSize(200.dp, 220.dp), sample) {
        onAllNodes(hasTextEqualTo(" · ")).assertCountEquals(2)
        onNode(hasTextEqualTo(" offline")).assertExists()
        onNode(hasTextEqualTo("as of 14:32")).assertExists()
    }

    @Test
    fun noOfflineCloneLeavesOfflineOut() {
        val summary = WatchSummary(clones = listOf(CloneRow("a", "a", CloneState.WORKING), CloneRow("b", "b", CloneState.IDLE)))
        val model = WidgetModel.of(FleetSnapshot.of(summary, 1L), configured = true) { "9:05" }
        show(DpSize(200.dp, 220.dp), model) {
            onNode(hasTextEqualTo("0")).assertExists()
            onNode(hasText("offline")).assertDoesNotExist()
            onAllNodes(hasTextEqualTo(" · ")).assertCountEquals(1)
        }
    }

    @Test
    fun beforeTheFirstSummaryTheRingIsEmpty() = show(DpSize(260.dp, 120.dp), WidgetModel.of(null, configured = false) { "x" }) {
        onNode(hasTextEqualTo("-")).assertExists()
        onNode(hasTextEqualTo("not set up")).assertExists()
        onNode(hasText("working")).assertDoesNotExist()
        onNode(hasText("as of")).assertDoesNotExist()
    }

    @Test
    fun aTapOpensTheAppAndTalkBackReadsTheFleet() = show(DpSize(130.dp, 130.dp), sample) {
        onNode(hasContentDescription("RMNG fleet: 2 need you, 4 working, 3 idle, 1 offline, as of 14:32"))
            .assertHasStartActivityClickAction<MainActivity>()
    }
}
