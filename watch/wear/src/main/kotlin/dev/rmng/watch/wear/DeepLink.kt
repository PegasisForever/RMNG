package dev.rmng.watch.wear

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import dev.rmng.watch.shared.CloneLink

/**
 * The intents that open [MainActivity] at a clone. The tile, the complication, the RMNG watch
 * face, a Live Update and alerts build them here, and MainActivity reads them with [target].
 *
 * Three forms:
 * - [ACTION_OPEN_CLONE] with [EXTRA_CLONE_ID] opens that clone. [EXTRA_OPEN_WAITING] true also
 *   opens its one waiting session, as the clone screen's Sessions button does.
 * - A [CloneLink] URI, `rmng-watch://clone/<clone id>`, opens that clone. The phone's "Open on
 *   watch" sends it, and a remote intent carries only an action, categories and a data URI.
 * - [ACTION_OPEN_ATTENTION] opens the first clone that needs the operator, as the fleet orders
 *   them, or the fleet when none does. A Watch Face Format Launch names only a component, with
 *   no action or extras, so the manifest has the activity alias [ATTENTION_ALIAS] for it, and a
 *   launch through that alias reads as this action too.
 *
 * The intents carry no task flags. MainActivity is `singleTask`: a start from a PendingIntent, a
 * tile, a watch face or another task reaches its one instance in its own task, through
 * `onNewIntent` while it runs. Wear OS's launcher guide asks apps to avoid FLAG_ACTIVITY_NEW_TASK
 * and FLAG_ACTIVITY_CLEAR_TOP, and names NEW_TASK as a cause of an app listed twice in Recents.
 */
object DeepLink {
    const val ACTION_OPEN_CLONE = "dev.rmng.watch.action.OPEN_CLONE"
    const val ACTION_OPEN_ATTENTION = "dev.rmng.watch.action.OPEN_ATTENTION"
    const val EXTRA_CLONE_ID = "dev.rmng.watch.extra.CLONE_ID"
    const val EXTRA_OPEN_WAITING = "dev.rmng.watch.extra.OPEN_WAITING"
    /** Boolean extra: the attention form, for a tile LaunchAction, which cannot set an action. */
    const val EXTRA_OPEN_ATTENTION = "dev.rmng.watch.extra.OPEN_ATTENTION"

    /** The exported activity alias of MainActivity that a watch face Launch names. */
    const val ATTENTION_ALIAS = "dev.rmng.watch.wear.AttentionLauncher"

    /** Where an intent asks the app to go. */
    sealed interface Target {
        data class Clone(val id: String, val openWaiting: Boolean) : Target
        data object Attention : Target
    }

    fun openClone(context: Context, cloneId: String, openWaiting: Boolean = false): Intent =
        Intent(ACTION_OPEN_CLONE)
            .setComponent(ComponentName(context, MainActivity::class.java))
            .putExtra(EXTRA_CLONE_ID, cloneId)
            .putExtra(EXTRA_OPEN_WAITING, openWaiting)

    fun openAttention(context: Context): Intent =
        Intent(ACTION_OPEN_ATTENTION).setComponent(ComponentName(context, MainActivity::class.java))

    /**
     * The target of [intent], or null for a plain launch. A launch through [ATTENTION_ALIAS] is
     * the attention form whatever else it carries, because a watch face Launch names only the
     * component. Otherwise a clone id, in the extras or the [CloneLink] URI, wins over
     * [ACTION_OPEN_ATTENTION] and [EXTRA_OPEN_ATTENTION]. The extras alone are enough, because a
     * tile's LaunchAction can carry a component and extras but no action. A clone action with
     * no id is null.
     *
     * A launch from Recents is null too: it replays the intent that started the task, and the
     * operator asked to come back, not to follow that link again.
     */
    fun target(intent: Intent?): Target? {
        if (intent == null || (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
        if (intent.component?.className == ATTENTION_ALIAS) return Target.Attention
        val id = intent.getStringExtra(EXTRA_CLONE_ID)?.takeIf { it.isNotBlank() }
        val linked = CloneLink.cloneId(intent.data)
        return when {
            id != null -> Target.Clone(id, intent.getBooleanExtra(EXTRA_OPEN_WAITING, false))
            linked != null -> Target.Clone(linked, openWaiting = false)
            intent.action == ACTION_OPEN_ATTENTION || intent.getBooleanExtra(EXTRA_OPEN_ATTENTION, false) -> Target.Attention
            else -> null
        }
    }
}
