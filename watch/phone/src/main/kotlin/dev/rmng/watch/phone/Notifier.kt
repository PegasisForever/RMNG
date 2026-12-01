package dev.rmng.watch.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.compose.ui.graphics.toArgb
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import dev.rmng.watch.phone.ui.RmngColors
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AttentionBrief
import dev.rmng.watch.shared.AttentionEvent
import dev.rmng.watch.shared.WebLink

/**
 * The phone's notifications. Attention notifications are MessagingStyle with Reply, Mark seen
 * and Mute actions: the clone's name is the conversation, and the agent (with its Claude, Codex
 * or Cursor mark as a bitmap avatar) is the sender. Android bridges them to the watch, where
 * Reply shows inline, voice reply works through the RemoteInput, and Open on watch opens the
 * RMNG watch app at the clone.
 */
class Notifier(context: Context) {
    private val context = context.applicationContext
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun ensureChannels() {
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_ATTENTION, "Clones that stopped working", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "One notification per clone that wants you, with Reply, Mark seen and Mute."
                },
                NotificationChannel(CHANNEL_STREAM, "Attention stream", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "The ongoing notification while the phone holds the attention stream."
                    setShowBadge(false)
                },
                NotificationChannel(CHANNEL_STOPPED, "Attention stream stopped", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Android stopped the attention stream. Open the app to start it again."
                },
                NotificationChannel(CHANNEL_RELAY, "Watch live view", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "The ongoing notification while the watch shows a live session or fleet through the phone."
                    setShowBadge(false)
                },
            ),
        )
    }

    fun canPost(): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    // -----------------------------------------------------------------------------------------
    // Attention notifications
    // -----------------------------------------------------------------------------------------

    /**
     * Posts (or replaces) the clone's notification for [event]. A MessagingStyle conversation
     * titled with the clone's name, with one message from [agent] (its mark as the avatar).
     * [alert] false posts it silently, for the second and later notifications of one reconnect.
     * The message is the server's [brief] when one came first, else a watch-length cut of the
     * agent's last words ([AttentionText.body]).
     */
    fun postAttention(event: AttentionEvent, serverUrl: String?, agent: Agent? = null, alert: Boolean = true, brief: String? = null) {
        val name = AttentionText.cloneName(event.id, event.title)
        val style = NotificationCompat.MessagingStyle(me())
            .setConversationTitle(name)
            .setGroupConversation(true)
            .addMessage(AttentionText.body(event, brief), event.at.takeIf { it > 0 } ?: System.currentTimeMillis(), agentPerson(agent, name))
        notify(AttentionText.tag(event.id), ID_ATTENTION, attention(event.id, name, style, alert, serverUrl))
    }

    /**
     * Puts [brief] in place of the message it summarizes, silently: the agent's message whose
     * time is the attention event's `at`. Replies and status lines after it stay. Returns false
     * when no such notification or message is showing, so the caller can keep the brief for the
     * post that is still on its way.
     */
    fun applyBrief(brief: AttentionBrief, serverUrl: String?): Boolean {
        if (brief.brief.isBlank()) return false
        val old = active(brief.id) ?: return false
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(old) ?: return false
        val index = style.messages.indexOfFirst { it.timestamp == brief.at && it.person?.key != ME_KEY }
        if (index < 0) return false
        val name = old.extras?.getString(EXTRA_NAME) ?: brief.id
        val rebuilt = NotificationCompat.MessagingStyle(me())
            .setConversationTitle(style.conversationTitle)
            .setGroupConversation(style.isGroupConversation)
        style.messages.forEachIndexed { i, m ->
            rebuilt.addMessage(if (i == index) brief.brief.trim() else m.text, m.timestamp, m.person)
        }
        notify(AttentionText.tag(brief.id), ID_ATTENTION, attention(brief.id, name, rebuilt, alert = false, serverUrl))
        return true
    }

    /**
     * Adds a line to the clone's notification, silently: the operator's reply ([fromMe]) or a
     * status line. Re-posting also ends the reply spinner on the phone and the watch. Builds a
     * fresh notification when the old one is gone.
     */
    fun appendLine(clone: String, text: String, fromMe: Boolean, serverUrl: String?) {
        val old = active(clone)
        val name = old?.extras?.getString(EXTRA_NAME) ?: clone
        val style = old?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it) }
            ?: NotificationCompat.MessagingStyle(me()).setConversationTitle(name).setGroupConversation(true)
        style.addMessage(text, System.currentTimeMillis(), if (fromMe) me() else rmngPerson())
        notify(AttentionText.tag(clone), ID_ATTENTION, attention(clone, name, style, alert = false, serverUrl))
    }

    fun cancelAttention(clone: String) {
        manager.cancel(AttentionText.tag(clone), ID_ATTENTION)
    }

    /** Cancels the attention notifications of clones that no longer want the operator. */
    fun cancelAttentionExcept(attention: Collection<String>) {
        for (sbn in manager.activeNotifications) {
            if (sbn.id != ID_ATTENTION) continue
            val clone = AttentionText.cloneOfTag(sbn.tag) ?: continue
            if (clone !in attention) manager.cancel(sbn.tag, ID_ATTENTION)
        }
    }

    /** The clones with an attention notification showing now. */
    fun showingAttention(): Set<String> = manager.activeNotifications
        .filter { it.id == ID_ATTENTION }
        .mapNotNullTo(HashSet()) { AttentionText.cloneOfTag(it.tag) }

    private fun active(clone: String): Notification? {
        val tag = AttentionText.tag(clone)
        return manager.activeNotifications.firstOrNull { it.id == ID_ATTENTION && it.tag == tag }?.notification
    }

    private fun attention(
        clone: String,
        name: String,
        style: NotificationCompat.MessagingStyle,
        alert: Boolean,
        serverUrl: String?,
    ): Notification {
        val last = style.messages.lastOrNull()?.text
        val reply = RemoteInput.Builder(KEY_REPLY)
            .setLabel("Reply to $name")
            .setChoices(AttentionText.CHOICES.toTypedArray())
            .setAllowFreeFormInput(true)
            .build()
        val replyAction = NotificationCompat.Action.Builder(R.drawable.ic_reply, "Reply", actionIntent(ActionReceiver.ACTION_REPLY, clone, mutable = true))
            .addRemoteInput(reply)
            .setAllowGeneratedReplies(true)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .opensNothing()
            .extend(NotificationCompat.Action.WearableExtender().setHintDisplayActionInline(true))
            .build()
        val seenAction = NotificationCompat.Action.Builder(R.drawable.ic_done, "Mark seen", actionIntent(ActionReceiver.ACTION_SEEN, clone))
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .opensNothing()
            .build()
        val muteAction = NotificationCompat.Action.Builder(R.drawable.ic_mute, "Mute", actionIntent(ActionReceiver.ACTION_MUTE, clone))
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MUTE)
            .opensNothing()
            .build()
        // Runs on the phone, like every bridged action, and starts the watch app remotely.
        val openOnWatchAction = NotificationCompat.Action.Builder(R.drawable.ic_watch, OPEN_ON_WATCH, actionIntent(ActionReceiver.ACTION_OPEN_ON_WATCH, clone))
            .opensNothing()
            .build()
        return NotificationCompat.Builder(context, CHANNEL_ATTENTION)
            .setSmallIcon(R.drawable.ic_stat_rmng)
            .setColor(ACCENT)
            .setContentTitle(style.conversationTitle ?: name)
            .setContentText(last)
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setSilent(!alert)
            // A tap opens the clone in the web app and leaves the notification: it goes when the clone
            // leaves the attention list (seen there), so phone and watch follow the web app.
            // Only a swipe, Clear all or a watch dismissal fires the delete intent, which is
            // what keeps a reconnect from posting the clone again.
            .setAutoCancel(false)
            .setShowWhen(true)
            .setContentIntent(openClone(clone, serverUrl))
            .setDeleteIntent(actionIntent(ActionReceiver.ACTION_DISMISSED, clone))
            .addAction(replyAction)
            .addAction(seenAction)
            .addAction(muteAction)
            .extend(
                NotificationCompat.WearableExtender()
                    .setDismissalId(AttentionText.dismissalId(clone))
                    // Watch actions replace the phone's on the watch, so the list repeats them.
                    .addActions(listOf(replyAction, openOnWatchAction, seenAction, muteAction)),
            )
            .addExtras(Bundle().apply {
                putString(EXTRA_CLONE, clone)
                putString(EXTRA_NAME, name)
            })
            .build()
    }

    /**
     * setShowsUserInterface(false), also on the watch. androidx writes the watch's action list
     * without that flag, and it then reads as true, so the extras carry it under the key androidx
     * uses for the phone's list.
     */
    private fun NotificationCompat.Action.Builder.opensNothing() = setShowsUserInterface(false)
        .addExtras(Bundle().apply { putBoolean(EXTRA_SHOWS_USER_INTERFACE, false) })

    private fun actionIntent(action: String, clone: String, mutable: Boolean = false): PendingIntent {
        val intent = Intent(context, ActionReceiver::class.java)
            .setAction(action)
            .putExtra(EXTRA_CLONE, clone)
        // One PendingIntent per clone and action: the identifier keeps them apart.
        intent.identifier = "$action:$clone"
        // A RemoteInput fills in the reply, so the Reply intent must be mutable.
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, 0, intent, flags)
    }

    /**
     * Opens [clone]'s page in the web app ([WebLink.clone]), or this app when no server URL is
     * set. Each clone's link is its own data URI, so each clone gets its own PendingIntent.
     */
    private fun openClone(clone: String, serverUrl: String?): PendingIntent {
        val url = WebLink.clone(serverUrl, clone)
        val intent = if (url != null) {
            Intent(Intent.ACTION_VIEW, url.toUri())
        } else {
            Intent(context, MainActivity::class.java)
        }
        return PendingIntent.getActivity(context, 0, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
    }

    private fun me() = Person.Builder().setName(AttentionText.ME).setKey(ME_KEY).build()

    private fun rmngPerson() = Person.Builder()
        .setName(AttentionText.RMNG)
        .setKey("rmng")
        .setIcon(Avatars.icon(context, null))
        .setBot(true)
        .build()

    /** The sender of an attention message: the agent, with its mark, else the clone itself. */
    private fun agentPerson(agent: Agent?, cloneName: String): Person {
        val known = agent?.takeIf { it != Agent.UNKNOWN }
        return Person.Builder()
            .setName(known?.let(AttentionText::agentName) ?: cloneName)
            .setKey(known?.let { "agent:${it.name.lowercase()}" } ?: "clone:$cloneName")
            .setIcon(Avatars.icon(context, known))
            .setBot(true)
            .build()
    }

    // -----------------------------------------------------------------------------------------
    // The stream's own notifications
    // -----------------------------------------------------------------------------------------

    /** The foreground service notification. Stays on the phone. */
    fun stream(state: StreamState): Notification {
        val now = System.currentTimeMillis()
        val builder = NotificationCompat.Builder(context, CHANNEL_STREAM)
            .setSmallIcon(R.drawable.ic_stat_rmng)
            .setColor(ACCENT)
            .setContentTitle("Holding the attention stream")
            .setContentText(if (state.running) state.describe(now) else "Starting")
            .setOngoing(true)
            .setLocalOnly(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openApp())
            .addAction(0, "Stop", stopIntent())
        if (state is StreamState.Retrying) {
            builder.setContentText("Reconnecting (${state.error})")
                .setWhen(state.at)
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
        }
        return builder.build()
    }

    fun updateStream(state: StreamState) {
        notify(null, ID_STREAM, stream(state))
    }

    /** Says the stream stopped and why. A tap opens the app, which starts it again. */
    fun postStopped(text: String) {
        val n = NotificationCompat.Builder(context, CHANNEL_STOPPED)
            .setSmallIcon(R.drawable.ic_stat_rmng)
            .setContentTitle("Attention stream stopped")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .build()
        notify(null, ID_STOPPED, n)
    }

    fun cancelStopped() {
        manager.cancel(ID_STOPPED)
    }

    /** The relay service's notification, while the watch has a live stream open through the phone. */
    fun relay(): Notification = NotificationCompat.Builder(context, CHANNEL_RELAY)
        .setSmallIcon(R.drawable.ic_stat_rmng)
        .setColor(ACCENT)
        .setContentTitle("Relaying to the watch")
        .setContentText("The watch has a live view open")
        .setOngoing(true)
        .setLocalOnly(true)
        .setSilent(true)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setContentIntent(openApp())
        .build()

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE,
    )

    private fun stopIntent(): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, ActionReceiver::class.java).setAction(ActionReceiver.ACTION_STOP_STREAM),
        PendingIntent.FLAG_IMMUTABLE,
    )

    /** [canPost] checks the permission. Without it the notification is dropped. */
    @SuppressLint("MissingPermission")
    private fun notify(tag: String?, id: Int, notification: Notification) {
        if (!canPost()) return
        NotificationManagerCompat.from(context).notify(tag, id, notification)
    }

    companion object {
        const val CHANNEL_ATTENTION = "attention"

        /** The operator's [Person] key in an attention conversation. */
        private const val ME_KEY = "me"
        const val CHANNEL_STREAM = "stream"
        const val CHANNEL_STOPPED = "stream_stopped"
        const val CHANNEL_RELAY = "relay"

        /** With the tag [AttentionText.tag], one notification per clone. */
        const val ID_ATTENTION = 100
        const val ID_STREAM = 1
        const val ID_STOPPED = 2
        const val ID_RELAY = 3

        /** [RmngColors.Mine], the operator's green: the small icon's tint on the phone. */
        val ACCENT: Int = RmngColors.Mine.toArgb()

        const val KEY_REPLY = "reply"
        const val EXTRA_CLONE = "dev.rmng.watch.clone"
        const val EXTRA_NAME = "dev.rmng.watch.cloneName"

        /** The watch-only action's title. */
        const val OPEN_ON_WATCH = "Open on watch"

        /** NotificationCompat.Action.EXTRA_SHOWS_USER_INTERFACE, which androidx keeps package-private. */
        private const val EXTRA_SHOWS_USER_INTERFACE = "android.support.action.showsUserInterface"
    }
}
