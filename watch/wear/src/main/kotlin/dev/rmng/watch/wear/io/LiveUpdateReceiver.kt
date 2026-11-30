package dev.rmng.watch.wear.io

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.rmng.watch.wear.graph
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A Live Update's Unpin action, and its delete intent, which a swipe sends. Either one hides that
 * run's Live Update until the run ends ([LiveUpdates.dismissed]). Also the [SystemRunAlarm],
 * which ends the runs whose time ran out ([LiveUpdates.check]).
 */
class LiveUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_CHECK) {
            handle(context) { check() }
            return
        }
        val unpinned = when (intent.action) {
            ACTION_UNPIN -> true
            ACTION_DISMISSED -> false
            else -> return
        }
        val clone = intent.getStringExtra(EXTRA_CLONE) ?: return
        val run = intent.getLongExtra(EXTRA_RUN, 0L)
        handle(context) { dismissed(clone, run, unpinned) }
    }

    private fun handle(context: Context, work: suspend LiveUpdates.() -> Unit) {
        val graph = context.graph
        val pending = goAsync()
        graph.scope.launch {
            try {
                withTimeoutOrNull(TIMEOUT_MS) { graph.liveUpdates.work() }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_UNPIN = "dev.rmng.watch.action.RUN_UNPIN"
        const val ACTION_DISMISSED = "dev.rmng.watch.action.RUN_DISMISSED"

        /** [SystemRunAlarm]'s action. */
        const val ACTION_CHECK = "dev.rmng.watch.action.RUN_CHECK"
        const val EXTRA_CLONE = "dev.rmng.watch.extra.RUN_CLONE"

        /** The run's id, [dev.rmng.watch.wear.core.LiveRun.id]. */
        const val EXTRA_RUN = "dev.rmng.watch.extra.RUN_ID"

        /** A receiver in goAsync has about 10 s before Android reports it as not responding. */
        private const val TIMEOUT_MS = 9_000L
    }
}
