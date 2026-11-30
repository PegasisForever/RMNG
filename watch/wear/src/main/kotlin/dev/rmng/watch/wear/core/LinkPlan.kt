package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.DeepLink

/** What the fleet tells the operator about a deep link it could not follow, or not yet. */
sealed interface LinkNotice {
    val text: String

    /** The link waits for the first summary. */
    data object Waiting : LinkNotice {
        override val text = "Waiting for the fleet"
    }

    /**
     * The summary has no clone [id]. The id comes from whatever app sent the link, so it shows
     * only when it could be a clone's name (the server's hostname rule, `is_dns_label` in
     * control-server provision.rs): another app cannot put its own words in the app's chip.
     */
    data class Missing(val id: String) : LinkNotice {
        override val text get() = if (CLONE_NAME.matches(id)) "No clone $id" else "No such clone"
    }

    /** No summary came in time. */
    data object NoFleet : LinkNotice {
        override val text = "No fleet data yet"
    }
}

/** Lowercase letters, digits and hyphens, 1 to 63 of them, with no hyphen at either end. */
private val CLONE_NAME = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

/** Where a deep link lands, decided against the fleet summary. Every link lands on the fleet first. */
sealed interface LinkPlan {
    /** Opens [id] over the fleet. [openWaiting]: then Sessions, which opens its one waiting session. */
    data class Open(val id: String, val openWaiting: Boolean) : LinkPlan

    /** Stays on the fleet. [notice] says why, or is null when the fleet's own count says it. */
    data class Stay(val notice: LinkNotice?) : LinkPlan

    companion object {
        /**
         * A clone opens when the summary has it. Its waiting session opens too when the link asks
         * and the summary still shows exactly one, the rule of the clone screen's Sessions button.
         * The attention form opens [AttentionLead.of], the clone the complication names, and its
         * waiting session as the complication's tap would. With nothing that needs the operator
         * it stays on the fleet. A null [summary] means none came in time.
         */
        fun of(target: DeepLink.Target, summary: WatchSummary?): LinkPlan = when (target) {
            is DeepLink.Target.Clone -> {
                val row = summary?.clone(target.id)
                when {
                    summary == null -> Stay(LinkNotice.NoFleet)
                    row == null -> Stay(LinkNotice.Missing(target.id))
                    else -> Open(target.id, target.openWaiting && row.sessions?.waiting == 1)
                }
            }
            DeepLink.Target.Attention -> when (summary) {
                null -> Stay(LinkNotice.NoFleet)
                else -> AttentionLead.of(summary)?.let { Open(it.id, it.oneWaiting) } ?: Stay(null)
            }
        }
    }
}
