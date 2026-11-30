package dev.rmng.watch.wear.io

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.wear.DeepLink
import dev.rmng.watch.wear.MainActivity
import dev.rmng.watch.wear.R
import dev.rmng.watch.wear.core.LiveRun
import dev.rmng.watch.wear.core.LiveRuns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The Live Update as Android receives it, on Robolectric at API 36. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class LiveUpdateNotifierTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val now = 1_800_000_000_000L
    private val run = LiveRun(
        clone = "we-142",
        title = "Fix login redirect",
        id = now - 60_000,
        sentAt = now - 15_000,
        deadline = now - 15_000 + LiveRuns.TIMEOUT_MS,
    )

    private fun built(promoted: Boolean = true): Notification = LiveUpdateNotifier(app) { promoted }.build(run, now, promoted)

    @Test fun itIsAnOngoingLiveUpdateRequest() {
        val n = built()
        assertTrue(n.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue("updates never buzz again", n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertFalse("a tap leaves it", n.flags and Notification.FLAG_AUTO_CANCEL != 0)
        assertTrue(NotificationCompat.isRequestPromotedOngoing(n))
        assertFalse(n.extras.getBoolean(Notification.EXTRA_COLORIZED))
        assertEquals(NotificationCompat.CATEGORY_PROGRESS, n.category)
    }

    /** Wear OS 7's own test: requested, ongoing, titled, a promotable style, not colorized, no custom views. */
    @Config(sdk = [37])
    @Test fun onApi37ItHasEveryPromotableCharacteristic() {
        assertTrue(built().hasPromotableCharacteristics())
        assertFalse("the plain form does not ask", built(promoted = false).hasPromotableCharacteristics())
    }

    @Test fun itShowsTheCloneTheWorkAndAChronometerFromTheSend() {
        val n = built()
        assertEquals("Fix login redirect", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Agent working", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(run.sentAt, n.`when`)
        assertTrue(n.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
        assertNull("the chip shows the chronometer, not a word", NotificationCompat.getShortCriticalText(n))
        assertEquals(Notification.ProgressStyle::class.java.name, n.extras.getString(Notification.EXTRA_TEMPLATE))
        assertTrue(n.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertEquals(app.getColor(R.color.rmng_work), n.color)
        assertEquals(R.drawable.ic_tile, n.smallIcon.resId)
    }

    @Test fun itTimesOutAtTheRunsDeadline() {
        assertEquals(run.deadline - now, built().timeoutAfter)
    }

    @Test fun withoutPromotionItIsAPlainOngoingNotification() {
        val n = built(promoted = false)
        assertFalse(NotificationCompat.isRequestPromotedOngoing(n))
        assertTrue(n.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals("Fix login redirect", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
    }

    @Test fun itsChannelIsSilentButNotMin() {
        LiveUpdateNotifier(app).ensureChannel()
        val channel = manager.getNotificationChannel(LiveUpdateNotifier.CHANNEL)
        assertEquals(LiveUpdateNotifier.CHANNEL, built().channelId)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel.importance)
        assertNull(channel.sound)
        assertFalse(channel.shouldVibrate())
    }

    @Test fun aTapOpensTheClone() {
        val tap = shadowOf(built().contentIntent)
        assertTrue(tap.isActivity)
        val intent = tap.savedIntent
        assertEquals(MainActivity::class.java.name, intent.component?.className)
        assertEquals(DeepLink.Target.Clone("we-142", openWaiting = false), DeepLink.target(intent))
    }

    @Test fun unpinAndASwipeReachTheReceiverWithTheRun() {
        val n = built()
        assertEquals(listOf("Unpin"), n.actions.map { it.title.toString() })
        val unpin = shadowOf(n.actions.single().actionIntent)
        assertTrue(unpin.isBroadcast)
        assertEquals(LiveUpdateReceiver.ACTION_UNPIN, unpin.savedIntent.action)
        assertEquals("we-142", unpin.savedIntent.getStringExtra(LiveUpdateReceiver.EXTRA_CLONE))
        assertEquals(run.id, unpin.savedIntent.getLongExtra(LiveUpdateReceiver.EXTRA_RUN, 0))
        assertFalse(NotificationCompat.getAction(n, 0)!!.showsUserInterface)

        val delete = shadowOf(n.deleteIntent)
        assertTrue(delete.isBroadcast)
        assertEquals(LiveUpdateReceiver.ACTION_DISMISSED, delete.savedIntent.action)
        assertEquals(run.id, delete.savedIntent.getLongExtra(LiveUpdateReceiver.EXTRA_RUN, 0))
    }

    @Test fun eachCloneHasItsOwnIntents() {
        val other = LiveUpdateNotifier(app) { true }.build(run.copy(clone = "we-155", title = "Usage reset banner"), now, true)
        val mine = built()
        assertEquals("we-155", shadowOf(other.deleteIntent).savedIntent.getStringExtra(LiveUpdateReceiver.EXTRA_CLONE))
        assertEquals("we-142", shadowOf(mine.deleteIntent).savedIntent.getStringExtra(LiveUpdateReceiver.EXTRA_CLONE))
        assertEquals(DeepLink.Target.Clone("we-155", false), DeepLink.target(shadowOf(other.contentIntent).savedIntent))
        assertEquals(DeepLink.Target.Clone("we-142", false), DeepLink.target(shadowOf(mine.contentIntent).savedIntent))
    }

    @Test fun itPostsOnlyWithThePermissionAndOnePerClone() {
        val notifier = LiveUpdateNotifier(app) { true }
        notifier.show(run, now)
        assertEquals(0, manager.activeNotifications.size)

        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifier.show(run, now)
        notifier.show(run.copy(clone = "we-155"), now)
        assertEquals(setOf("we-142", "we-155"), manager.activeNotifications.map { it.tag }.toSet())
        assertTrue(manager.activeNotifications.all { it.id == LiveUpdateNotifier.ID })

        notifier.hide("we-142")
        assertEquals(listOf("we-155"), manager.activeNotifications.map { it.tag })
    }
}
