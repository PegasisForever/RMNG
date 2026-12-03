package dev.rmng.watch.wear.io

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.rmng.watch.shared.rmngDataStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Clears what the "Agent working" Live Update of watch app 0.2 can have left on the watch: its
 * posted notifications, their "runs" channel, the alarm that ended a run, and its two DataStore
 * keys. MainActivity runs [clear] each time it starts, and the [DONE] key makes every run after
 * the first one that finished a single DataStore read.
 */
class LiveUpdateLeftovers(context: Context) {
    private val context = context.applicationContext
    private val store = this.context.rmngDataStore

    /** Clears the leftovers once. A failure leaves [DONE] unset, so the next start tries again. */
    suspend fun clear() {
        try {
            if (store.data.first()[DONE] == true) return
            withContext(Dispatchers.IO) {
                val notifications = context.getSystemService(NotificationManager::class.java)
                notifications?.activeNotifications
                    ?.filter { it.id == NOTIFICATION_ID }
                    ?.forEach { notifications.cancel(it.tag, it.id) }
                notifications?.deleteNotificationChannel(CHANNEL)
                alarm()?.let {
                    context.getSystemService(AlarmManager::class.java)?.cancel(it)
                    it.cancel()
                }
            }
            store.edit {
                it.remove(RUNS)
                it.remove(ASKED)
                it[DONE] = true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best effort: a notification left behind times out within 30 minutes.
        }
    }

    /** The alarm's PendingIntent when the system still holds it, else null. */
    private fun alarm(): PendingIntent? {
        val intent = Intent().setClassName(context, RECEIVER).setAction(ACTION_CHECK)
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)
    }

    companion object {
        /** The notification id. Each clone's notification had its own tag, the clone id. */
        const val NOTIFICATION_ID = 0x52554E
        const val CHANNEL = "runs"

        /** The receiver the alarm went to. The class is gone, so the name is a string. */
        const val RECEIVER = "dev.rmng.watch.wear.io.LiveUpdateReceiver"
        const val ACTION_CHECK = "dev.rmng.watch.action.RUN_CHECK"

        val RUNS = stringPreferencesKey("wear.liveRuns")
        val ASKED = booleanPreferencesKey("wear.liveUpdates.asked")

        /** Set once the leftovers are cleared. */
        val DONE = booleanPreferencesKey("wear.liveUpdates.cleared")
    }
}
