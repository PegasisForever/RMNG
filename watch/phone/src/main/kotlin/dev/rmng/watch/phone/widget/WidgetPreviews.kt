package dev.rmng.watch.phone.widget

import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.collection.intSetOf
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.glance.appwidget.GlanceAppWidgetManager
import dev.rmng.watch.shared.rmngDataStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * The widget picker's generated preview, Android 15 and later: [FleetWidget.providePreview] on
 * a sample fleet. Android limits how often an app sets it, so the app sets it once per
 * [VERSION] and keeps the version it set in its DataStore. Older Android shows the static
 * `widget_preview` layout instead.
 */
object WidgetPreviews {
    /** Raise it when the widget's look changes, so the picker gets the new preview. */
    const val VERSION = 1

    internal val SET = intPreferencesKey("widget.previewVersion")

    /**
     * Composes the previews, draws their rings and calls the system on [Dispatchers.Default],
     * so the app's first frames on the main thread do not wait for it.
     */
    suspend fun publish(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return
        publish(context) { withContext(Dispatchers.Default) { setPreviews(context) } }
    }

    /** [set] sets the preview and returns Glance's result code. */
    internal suspend fun publish(context: Context, set: suspend () -> Int) {
        val store = context.applicationContext.rmngDataStore
        if (store.data.first()[SET] == VERSION) return
        try {
            if (set() == GlanceAppWidgetManager.SET_WIDGET_PREVIEWS_RESULT_SUCCESS) {
                store.edit { it[SET] = VERSION }
            } else {
                Log.i(TAG, "widget preview rate limited, the next app start tries again")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "widget preview failed", e)
        }
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private suspend fun setPreviews(context: Context): Int =
        GlanceAppWidgetManager(context).setWidgetPreviews(
            FleetWidgetReceiver::class,
            intSetOf(AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN),
        )

    private const val TAG = "RmngWidget"
}
