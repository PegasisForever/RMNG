package dev.rmng.watch.wear.io

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock

/** Runs [LiveUpdates.check] at a time, also when the app's process is cached, frozen or gone. */
interface RunAlarm {
    /** Sets the one alarm to [at], epoch ms, in place of any earlier one. The time is [now]. */
    fun set(at: Long, now: Long)

    fun cancel()

    /** No alarm: the timer in [LiveUpdates]' scope is the only one. */
    object None : RunAlarm {
        override fun set(at: Long, now: Long) = Unit

        override fun cancel() = Unit
    }
}

/**
 * [RunAlarm] through [AlarmManager]: an inexact ELAPSED_REALTIME alarm to [LiveUpdateReceiver].
 * It needs no permission. Android may deliver it late, and while the watch sleeps it waits for
 * the next wake, when the Live Update can show again. Elapsed time counts the sleep, which a
 * coroutine delay on the main thread does not.
 */
class SystemRunAlarm(context: Context) : RunAlarm {
    private val context = context.applicationContext
    private val alarms = this.context.getSystemService(AlarmManager::class.java)

    override fun set(at: Long, now: Long) {
        alarms?.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + (at - now).coerceAtLeast(0), intent())
    }

    override fun cancel() {
        alarms?.cancel(intent())
    }

    private fun intent(): PendingIntent {
        val intent = Intent(context, LiveUpdateReceiver::class.java).setAction(LiveUpdateReceiver.ACTION_CHECK)
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}
