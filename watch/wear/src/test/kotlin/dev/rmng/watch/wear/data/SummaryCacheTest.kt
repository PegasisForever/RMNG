package dev.rmng.watch.wear.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.shared.rmngDataStore
import dev.rmng.watch.wear.shots.ShotData
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class SummaryCacheTest {
    /** The tile reads the summary and its save time together: the age line is the shown summary's. */
    @Test fun theSummaryAndItsSaveTimeComeBackTogether() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // The rmng DataStore is one instance for the whole Robolectric sandbox: another test
        // class may have saved a summary in it.
        context.rmngDataStore.edit { it.clear() }
        val cache = SummaryCache(context)
        assertEquals(null to null, cache.loadStamped())
        cache.save(ShotData.fleet)
        val json = cache.loadJson()!!
        val other = ShotData.fleet.copy(attention = emptyList())
        cache.saveJson(SummaryCacheJson.of(other), at = 1_000L)
        assertEquals(other to 1_000L, cache.loadStamped())
        // The same JSON again stores nothing: the time stays.
        assertFalse(cache.saveJson(SummaryCacheJson.of(other), at = 2_000L))
        assertEquals(1_000L, cache.loadStamped().second)
        cache.saveJson(json, at = 3_000L)
        assertEquals(ShotData.fleet to 3_000L, cache.loadStamped())
    }

    private object SummaryCacheJson {
        fun of(s: dev.rmng.watch.shared.WatchSummary): String =
            dev.rmng.watch.shared.RmngJson.encodeToString(dev.rmng.watch.shared.WatchSummary.serializer(), s)
    }
}
