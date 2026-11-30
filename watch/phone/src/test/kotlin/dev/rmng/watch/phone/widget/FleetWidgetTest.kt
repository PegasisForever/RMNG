package dev.rmng.watch.phone.widget

import android.app.Application
import android.appwidget.AppWidgetProviderInfo
import android.text.format.DateFormat
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.edit
import androidx.glance.appwidget.compose
import androidx.glance.appwidget.composeForPreview
import dev.rmng.watch.phone.FleetSnapshot
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.RmngJson
import dev.rmng.watch.shared.ServerConfig
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.shared.rmngDataStore
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The widget end to end: from the stored summary or [WidgetFeed] to the launcher's views. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h914dp-night-420dpi")
class FleetWidgetTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val large = DpSize(200.dp, 220.dp)

    @After
    fun clear() {
        WidgetFeed.set(null)
    }

    private fun store(summary: WatchSummary?, savedAt: Long?, url: String?) = runBlocking {
        app.rmngDataStore.edit {
            if (summary == null) it.remove(SummaryCache.SUMMARY_JSON) else it[SummaryCache.SUMMARY_JSON] = RmngJson.encodeToString(WatchSummary.serializer(), summary)
            if (savedAt == null) it.remove(SummaryCache.SAVED_AT) else it[SummaryCache.SAVED_AT] = savedAt
            if (url == null) it.remove(ServerConfig.SERVER_URL) else it[ServerConfig.SERVER_URL] = url
        }
    }

    /** The texts of the views the launcher would show for the widget at [size]. */
    private fun texts(size: DpSize): List<String> {
        val views = runBlocking { FleetWidget().compose(app, size = size) }
        return textsOf(views.apply(app, FrameLayout(app)))
    }

    private fun textsOf(view: View): List<String> = when (view) {
        is TextView -> listOf(view.text.toString())
        is ViewGroup -> (0 until view.childCount).flatMap { textsOf(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun stamp(at: Long) = WidgetClock.stamp(at, System.currentTimeMillis(), ZoneId.systemDefault(), Locale.getDefault(), DateFormat.is24HourFormat(app))

    @Test
    fun theWidgetShowsTheStoredSummary() {
        val at = System.currentTimeMillis() - 5 * 60_000
        store(Sample.summary, at, "https://box.tail1234.ts.net")
        val texts = texts(large)
        assertTrue(texts.toString(), "2" in texts && "need you" in texts)
        assertTrue(texts.toString(), "4" in texts && " working" in texts && " offline" in texts)
        assertTrue(texts.toString(), "as of ${stamp(at)}" in texts)
    }

    @Test
    fun theFleetTheUpdaterPassedOnWinsOverTheCache() {
        store(Sample.summary, 1L, "https://box.tail1234.ts.net")
        val three = WatchSummary(
            attention = listOf("a", "b", "c"),
            clones = listOf("a", "b", "c").map { CloneRow(it, it, CloneState.IDLE, unread = true) },
        )
        val at = System.currentTimeMillis()
        WidgetFeed.set(FleetSnapshot.of(three, at))
        val texts = texts(large)
        assertTrue(texts.toString(), "3" in texts)
        assertFalse("no offline clone", " offline" in texts)
        assertTrue(texts.toString(), "as of ${stamp(at)}" in texts)
    }

    @Test
    fun aNewerCachedSummaryWinsOverAnOlderFleet() {
        // A change waited for the end of its minute, and the service ended first.
        val at = System.currentTimeMillis()
        store(Sample.summary, at, "https://box.tail1234.ts.net")
        WidgetFeed.set(FleetSnapshot.of(WatchSummary(clones = listOf(CloneRow("a", "a", CloneState.WORKING))), at - 30_000))
        val texts = texts(large)
        assertTrue(texts.toString(), "2" in texts && " offline" in texts)
        assertTrue(texts.toString(), "as of ${stamp(at)}" in texts)
    }

    @Test
    fun beforeTheFirstSummaryItSaysWhy() {
        store(null, null, null)
        assertTrue("not set up" in texts(large))
        store(null, null, "https://box.tail1234.ts.net")
        assertTrue("no summary" in texts(large))
    }

    @Test
    fun thePreviewIsTheSampleFleetWithNoTime() {
        val views = runBlocking { FleetWidget().composeForPreview(app, AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN) }
        val texts = textsOf(views.apply(app, FrameLayout(app)))
        assertTrue(texts.toString(), "2" in texts && "need you" in texts)
        assertEquals("a made-up time would mislead", emptyList<String>(), texts.filter { it.startsWith("as of") })
    }
}
