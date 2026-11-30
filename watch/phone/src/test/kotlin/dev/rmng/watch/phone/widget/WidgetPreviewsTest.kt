package dev.rmng.watch.phone.widget

import android.app.Application
import androidx.datastore.preferences.core.edit
import androidx.glance.appwidget.GlanceAppWidgetManager
import dev.rmng.watch.shared.rmngDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** The picker preview is set once per version, and tried again after a refusal. */
@RunWith(RobolectricTestRunner::class)
class WidgetPreviewsTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private var calls = 0

    @Before
    fun forget() = runBlocking {
        app.rmngDataStore.edit { it.remove(WidgetPreviews.SET) }
        Unit
    }

    private fun stored(): Int? = runBlocking { app.rmngDataStore.data.first()[WidgetPreviews.SET] }

    private fun publish(result: () -> Int) = runBlocking {
        WidgetPreviews.publish(app) {
            calls++
            result()
        }
    }

    @Test
    fun aSetPreviewIsNotSetAgain() {
        publish { GlanceAppWidgetManager.SET_WIDGET_PREVIEWS_RESULT_SUCCESS }
        assertEquals(WidgetPreviews.VERSION, stored())
        publish { GlanceAppWidgetManager.SET_WIDGET_PREVIEWS_RESULT_SUCCESS }
        assertEquals(1, calls)
    }

    @Test
    fun aRateLimitedPreviewIsTriedOnTheNextStart() {
        publish { GlanceAppWidgetManager.SET_WIDGET_PREVIEWS_RESULT_RATE_LIMITED }
        assertNull(stored())
        publish { GlanceAppWidgetManager.SET_WIDGET_PREVIEWS_RESULT_SUCCESS }
        assertEquals(2, calls)
        assertEquals(WidgetPreviews.VERSION, stored())
    }

    @Test
    fun aFailureIsLoggedAndTriedAgain() {
        publish { error("no widget service") }
        assertNull(stored())
    }

    @Test
    fun anOlderVersionIsReplaced() {
        runBlocking { app.rmngDataStore.edit { it[WidgetPreviews.SET] = WidgetPreviews.VERSION - 1 } }
        publish { GlanceAppWidgetManager.SET_WIDGET_PREVIEWS_RESULT_SUCCESS }
        assertEquals(1, calls)
        assertEquals(WidgetPreviews.VERSION, stored())
    }
}
