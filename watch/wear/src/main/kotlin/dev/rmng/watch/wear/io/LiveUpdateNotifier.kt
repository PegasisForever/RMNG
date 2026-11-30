package dev.rmng.watch.wear.io

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.rmng.watch.wear.DeepLink
import dev.rmng.watch.wear.R
import dev.rmng.watch.wear.core.LiveRun

/** Where [LiveUpdates] shows its runs. */
interface RunSurface {
    /** The app holds POST_NOTIFICATIONS. */
    fun permitted(): Boolean

    fun show(run: LiveRun, now: Long)

    fun hide(clone: String)
}

/**
 * The Live Update of a [LiveRun]: an ongoing notification that asks to be promoted. It has the
 * clone's title, "Agent working", an indeterminate progress bar in the working blue, and a
 * chronometer from the newest send, which a promoted notification's status chip shows. A tap
 * opens the clone ([DeepLink.openClone]). Unpin and a swipe hide it for the rest of the run
 * ([LiveUpdateReceiver]). It times out at the run's deadline, also when the app's process is gone.
 *
 * When the system does not allow promotion ([promotable]), the same notification posts without
 * the request: a plain ongoing notification.
 */
class LiveUpdateNotifier(
    context: Context,
    private val promotable: () -> Boolean = { canPromote(context) },
) : RunSurface {
    private val context = context.applicationContext
    private val manager = NotificationManagerCompat.from(this.context)

    /**
     * A Live Update cannot use IMPORTANCE_MIN. The channel makes no sound and no vibration: the
     * send already played its haptic.
     */
    fun ensureChannel() {
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName("Agent runs")
                .setDescription("While an agent works on a reply you sent from the watch")
                .setSound(null, null)
                .setVibrationEnabled(false)
                .setShowBadge(false)
                .build(),
        )
    }

    override fun permitted(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    override fun show(run: LiveRun, now: Long) {
        if (!permitted() || !manager.areNotificationsEnabled()) return
        ensureChannel()
        try {
            manager.notify(run.clone, ID, build(run, now, promotable()))
        } catch (_: SecurityException) {
            // The permission went between the check and the post.
        }
    }

    override fun hide(clone: String) = manager.cancel(clone, ID)

    /** The notification of [run] posted at [now]. [promoted]: it asks to be a Live Update. */
    fun build(run: LiveRun, now: Long, promoted: Boolean): Notification {
        val work = ContextCompat.getColor(context, R.color.rmng_work)
        val unpin = NotificationCompat.Action.Builder(R.drawable.ic_unpin, UNPIN, receiver(LiveUpdateReceiver.ACTION_UNPIN, run))
            .setShowsUserInterface(false)
            .build()
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile)
            .setColor(work)
            .setContentTitle(run.title)
            .setContentText(WORKING)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setWhen(run.sentAt)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setTimeoutAfter((run.deadline - now).coerceAtLeast(1))
            // One segment colors the indeterminate bar.
            .setStyle(
                NotificationCompat.ProgressStyle()
                    .setProgressIndeterminate(true)
                    .addProgressSegment(NotificationCompat.ProgressStyle.Segment(SEGMENT).setColor(work)),
            )
            .setContentIntent(open(run.clone))
            .setDeleteIntent(receiver(LiveUpdateReceiver.ACTION_DISMISSED, run))
            .addAction(unpin)
            .setRequestPromotedOngoing(promoted)
            .build()
    }

    private fun open(clone: String): PendingIntent {
        // The identifier keeps it apart from the complication's tap, which has the same action.
        val intent = DeepLink.openClone(context, clone).setIdentifier("run:$clone")
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun receiver(action: String, run: LiveRun): PendingIntent {
        val intent = Intent(context, LiveUpdateReceiver::class.java)
            .setAction(action)
            .putExtra(LiveUpdateReceiver.EXTRA_CLONE, run.clone)
            .putExtra(LiveUpdateReceiver.EXTRA_RUN, run.id)
            .setIdentifier("$action:${run.clone}")
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    companion object {
        const val CHANNEL = "runs"

        /** The notification id. Its tag is the clone id, so each clone has its own. */
        const val ID = 0x52554E
        const val WORKING = "Agent working"
        const val UNPIN = "Unpin"
        private const val SEGMENT = 100

        /** False below API 36, and when the system refuses the question. */
        fun canPromote(context: Context): Boolean =
            try {
                NotificationManagerCompat.from(context).canPostPromotedNotifications()
            } catch (_: RuntimeException) {
                false
            }
    }
}
