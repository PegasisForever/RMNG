package dev.rmng.watch.wear.io

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.shared.rmngDataStore
import dev.rmng.watch.wear.R
import dev.rmng.watch.wear.io.LiveUpdateLeftovers.Companion.ASKED
import dev.rmng.watch.wear.io.LiveUpdateLeftovers.Companion.DONE
import dev.rmng.watch.wear.io.LiveUpdateLeftovers.Companion.RUNS
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** What the 0.2 Live Update left on the watch goes on the first start after the update, and only that. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class LiveUpdateLeftoversTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val alarms = context.getSystemService(AlarmManager::class.java)

    private fun post(tag: String, id: Int, channel: String) =
        manager.notify(tag, id, Notification.Builder(context, channel).setSmallIcon(R.drawable.ic_tile).setContentTitle(tag).build())

    /** The PendingIntent the 0.2 app set its alarm with: Intent(context, LiveUpdateReceiver::class.java). */
    private fun oldAlarm(): PendingIntent {
        val intent = Intent()
            .setComponent(ComponentName(context.packageName, LiveUpdateLeftovers.RECEIVER))
            .setAction(LiveUpdateLeftovers.ACTION_CHECK)
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    @Test fun itClearsTheLiveUpdateOnceAndLeavesTheRest() = runBlocking {
        // The rmng DataStore is one instance for the whole Robolectric sandbox.
        context.rmngDataStore.edit {
            it.remove(DONE)
            it[RUNS] = """{"runs":[{"clone":"we-142","title":"Fix login redirect","id":1,"sentAt":1,"deadline":2}]}"""
            it[ASKED] = true
            it[SummaryCache.SAVED_AT] = 1_000L
        }
        manager.createNotificationChannel(NotificationChannel(LiveUpdateLeftovers.CHANNEL, "Agent runs", NotificationManager.IMPORTANCE_DEFAULT))
        manager.createNotificationChannel(NotificationChannel("other", "Other", NotificationManager.IMPORTANCE_DEFAULT))
        post("we-142", LiveUpdateLeftovers.NOTIFICATION_ID, LiveUpdateLeftovers.CHANNEL)
        post("we-155", LiveUpdateLeftovers.NOTIFICATION_ID, LiveUpdateLeftovers.CHANNEL)
        post("other", 7, "other")
        alarms.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 90_000, oldAlarm())
        assertNotNull(shadowOf(alarms).peekNextScheduledAlarm())

        LiveUpdateLeftovers(context).clear()

        assertEquals(listOf(7), manager.activeNotifications.map { it.id })
        assertNull(manager.getNotificationChannel(LiveUpdateLeftovers.CHANNEL))
        assertNotNull(manager.getNotificationChannel("other"))
        assertNull("the alarm is cancelled", shadowOf(alarms).peekNextScheduledAlarm())
        val prefs = context.rmngDataStore.data.first()
        assertNull(prefs[RUNS])
        assertNull(prefs[ASKED])
        assertEquals(true, prefs[DONE])
        assertEquals("other keys stay", 1_000L, prefs[SummaryCache.SAVED_AT])

        // Once: a later start reads the mark and touches nothing.
        context.rmngDataStore.edit { it[ASKED] = true }
        LiveUpdateLeftovers(context).clear()
        assertEquals(true, context.rmngDataStore.data.first()[ASKED])
    }

    @Test fun aFreshInstallHasNothingToClear() = runBlocking {
        context.rmngDataStore.edit { it.remove(DONE) }
        LiveUpdateLeftovers(context).clear()
        assertEquals(true, context.rmngDataStore.data.first()[DONE])
        assertEquals(emptyList<Int>(), manager.activeNotifications.map { it.id })
    }
}
