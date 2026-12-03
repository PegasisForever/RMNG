package dev.rmng.watch.phone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.RemoteInput
import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.shared.ServerConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Handles the notification actions, from the phone or bridged from the watch: Reply, Mark seen,
 * Mute, Open on watch, and Stop on the stream notification. The Reply choices "Show on desk" and
 * "Mark seen" send no text: they act as their own actions. Each call runs in [goAsync] under a
 * timeout, and the notification then shows what happened. Also gets the attention
 * notifications' delete intent, so a dismissed clone is not posted again when the stream
 * reconnects.
 */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val action = intent.action ?: return
        if (action == ACTION_STOP_STREAM) {
            val pending = goAsync()
            scope.launch {
                try {
                    PhoneSettings(app).setHold(false)
                    AttentionService.stop(app)
                } finally {
                    pending.finish()
                }
            }
            return
        }
        val clone = intent.getStringExtra(Notifier.EXTRA_CLONE) ?: return
        if (action == ACTION_DISMISSED) {
            val pending = goAsync()
            scope.launch {
                try {
                    PhoneSettings(app).addDismissed(clone)
                } finally {
                    pending.finish()
                }
            }
            return
        }
        val reply = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(Notifier.KEY_REPLY)?.toString()?.trim()
        val pending = goAsync()
        scope.launch {
            try {
                handle(app, action, clone, reply)
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun handle(context: Context, requested: String, clone: String, reply: String?) {
        val notifier = Notifier(context)
        val url = ServerConfig(context).load()
        if (requested == ACTION_OPEN_ON_WATCH) {
            openOnWatch(context, notifier, clone, url)
            return
        }
        // The first two reply choices send no text. The first is the one a double pinch on the
        // watch sends.
        val action = when {
            requested != ACTION_REPLY -> requested
            AttentionText.showsOnDesk(reply) -> SHOW_ON_DESK
            AttentionText.marksSeen(reply) -> ACTION_SEEN
            else -> requested
        }
        val failure = when (action) {
            ACTION_REPLY -> "Not sent"
            SHOW_ON_DESK -> "Not shown on desk"
            ACTION_SEEN -> "Not marked seen"
            ACTION_MUTE -> "Not muted"
            else -> return
        }
        if (action == ACTION_REPLY && reply.isNullOrEmpty()) {
            // An empty reply still ends the spinner.
            notifier.appendLine(clone, "Nothing to send", fromMe = false, url)
            return
        }
        // The reply reached the server: what is left (the mark seen) is best effort.
        var delivered = false
        try {
            withTimeout(TIMEOUT_MS) {
                val api = Backend.api(context) ?: throw IllegalStateException(Backend.NO_SERVER)
                when (action) {
                    ACTION_REPLY -> {
                        val text = reply!!
                        notifier.appendLine(clone, text, fromMe = true, url)
                        val target = ReplyRouter.deliver(api, clone, text)
                        delivered = true
                        notifier.appendLine(clone, AttentionText.sent(target), fromMe = false, url)
                        markSeen(api, clone)
                    }
                    // Cancelling sends no delete intent, so the receiver records these itself.
                    // Selecting a clone clears its unread on the server, as Mark seen does.
                    SHOW_ON_DESK -> {
                        api.activate(clone)
                        PhoneSettings(context).addDismissed(clone)
                        notifier.cancelAttention(clone)
                    }
                    ACTION_SEEN -> {
                        api.seen(clone)
                        PhoneSettings(context).addDismissed(clone)
                        notifier.cancelAttention(clone)
                    }
                    ACTION_MUTE -> {
                        api.mute(clone, true)
                        PhoneSettings(context).addDismissed(clone)
                        notifier.cancelAttention(clone)
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            val line = AttentionText.timedOut(failure, e, reply = action == ACTION_REPLY, delivered = delivered)
            if (line == null) {
                Log.w(TAG, "seen for $clone after a reply timed out")
            } else {
                notifier.appendLine(clone, line, fromMe = false, url)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "$action for $clone failed", e)
            notifier.appendLine(clone, AttentionText.failed(failure, e), fromMe = false, url)
        }
    }

    /** Starts the watch app at [clone]. The notification shows a line only when that fails. */
    private suspend fun openOnWatch(context: Context, notifier: Notifier, clone: String, url: String?) {
        try {
            withTimeout(TIMEOUT_MS) { OpenOnWatch.open(context, clone) }
        } catch (e: TimeoutCancellationException) {
            notifier.appendLine(clone, AttentionText.failed(AttentionText.NOT_OPENED, e), fromMe = false, url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "open on watch for $clone failed", e)
            notifier.appendLine(clone, AttentionText.failed(AttentionText.NOT_OPENED, e), fromMe = false, url)
        }
    }

    /**
     * A reply means the operator saw the clone. Clearing `unread` also re-arms the server's
     * attention edge, so the next stop notifies again. Best effort.
     */
    private suspend fun markSeen(api: RmngApi, clone: String) {
        try {
            api.seen(clone)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "seen for $clone after a reply failed", e)
        }
    }

    companion object {
        private const val TAG = "RmngActions"

        /** A receiver in [goAsync] has about 10 s before Android reports it as not responding. */
        private const val TIMEOUT_MS = 9_000L

        const val ACTION_REPLY = "dev.rmng.watch.action.REPLY"
        const val ACTION_SEEN = "dev.rmng.watch.action.SEEN"
        const val ACTION_MUTE = "dev.rmng.watch.action.MUTE"

        /** The watch-only action: starts the RMNG watch app at the clone, through [OpenOnWatch]. */
        const val ACTION_OPEN_ON_WATCH = "dev.rmng.watch.action.OPEN_ON_WATCH"
        const val ACTION_STOP_STREAM = "dev.rmng.watch.action.STOP_STREAM"

        /** The delete intent of an attention notification: a swipe, Clear all, or a dismissal on the watch. */
        const val ACTION_DISMISSED = "dev.rmng.watch.action.DISMISSED"

        /**
         * Not a notification action: Reply with [AttentionText.DESK_CHOICE] selects the clone on
         * every open desk (`POST /api/activate`).
         */
        private const val SHOW_ON_DESK = "dev.rmng.watch.action.SHOW_ON_DESK"

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
