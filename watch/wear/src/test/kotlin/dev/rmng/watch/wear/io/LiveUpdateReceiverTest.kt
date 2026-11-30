package dev.rmng.watch.wear.io

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.os.Looper
import android.os.SystemClock
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.shared.rmngDataStore
import dev.rmng.watch.wear.core.LiveRuns
import dev.rmng.watch.wear.graph
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A send posts the Live Update through the app's own [LiveUpdates], and Unpin or a swipe reach
 * [LiveUpdateReceiver] and hide that run for good. The DataStore is a singleton for the whole
 * sandbox, so each test clears the run keys first.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class LiveUpdateReceiverTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val clone = "we-142"

    @Before fun clean() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        runBlocking {
            app.rmngDataStore.edit {
                it.remove(DataStoreRunStore.RUNS)
                it.remove(SummaryCache.SUMMARY_JSON)
            }
        }
    }

    private fun posted(): Notification? = manager.activeNotifications.firstOrNull { it.tag == clone }?.notification

    private fun stored() = runBlocking { DataStoreRunStore(app).load() }

    private fun sendAndPost(at: Long): Notification {
        app.graph.liveUpdates.sent(clone, at)
        idleUntil { posted() != null }
        return posted()!!
    }

    @Test fun unpinHidesTheRunForGood() {
        val at = System.currentTimeMillis()
        val n = sendAndPost(at)
        assertEquals(at, n.`when`)
        fire(n.actions.single().actionIntent)
        idleUntil { posted() == null && stored().runs[clone]?.dismissed == true }

        // A second send in the same run posts nothing.
        app.graph.liveUpdates.sent(clone, at + 1_000)
        idleUntil { stored().runs[clone]?.sentAt == at + 1_000 }
        // The send's step saves before it shows. A check waits for the same lock, so it ends only
        // after that step's effects ran.
        val after = app.graph.scope.launch { app.graph.liveUpdates.check() }
        idleUntil { after.isCompleted }
        assertEquals(null, posted())
        assertTrue(stored().runs.getValue(clone).dismissed)
    }

    @Test fun aSwipeIsRememberedForTheRun() {
        val at = System.currentTimeMillis()
        val n = sendAndPost(at)
        // The system removed it already: the receiver only records the dismissal.
        manager.cancel(clone, LiveUpdateNotifier.ID)
        fire(n.deleteIntent)
        idleUntil { stored().runs[clone]?.dismissed == true }
        assertEquals(at, stored().runs.getValue(clone).id)
    }

    /**
     * The main looper's clock stands still here, as the timer in a frozen process does. Only the
     * alarm can end the run once its grace is over.
     */
    @Test fun theAlarmEndsARunAfterItsGrace() {
        // The stored summary has the clone needing the operator, as when the tile's Continue sends.
        val needs = WatchSummary(attention = listOf(clone), clones = listOf(CloneRow(clone, "Fix login redirect", CloneState.IDLE)))
        runBlocking { SummaryCache(app).save(needs) }
        val at = System.currentTimeMillis() - LiveRuns.GRACE_MS + 1_500
        sendAndPost(at)
        val alarm = shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms.single()
        assertEquals(AlarmManager.ELAPSED_REALTIME, alarm.type)
        assertTrue("the alarm is at the grace, not the deadline", alarm.triggerAtTime < SystemClock.elapsedRealtime() + 60_000)

        Thread.sleep((at + LiveRuns.GRACE_MS - System.currentTimeMillis()).coerceAtLeast(0) + 50)
        assertTrue(posted() != null)
        fire(alarm.operation!!)
        idleUntil { posted() == null && stored().runs.isEmpty() }
        assertTrue("the run ended, so no alarm is left", shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms.isEmpty())
    }

    private fun fire(intent: PendingIntent) {
        intent.send()
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Runs the main looper until [done], while DataStore works on its own threads. */
    private fun idleUntil(timeoutMs: Long = 10_000, done: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        val looper = shadowOf(Looper.getMainLooper())
        while (true) {
            looper.idle()
            if (done()) return
            check(System.nanoTime() < end) { "timed out" }
            Thread.sleep(5)
        }
    }
}
