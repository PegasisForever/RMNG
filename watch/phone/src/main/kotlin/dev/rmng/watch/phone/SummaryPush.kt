package dev.rmng.watch.phone

import dev.rmng.watch.shared.FleetCounts
import dev.rmng.watch.shared.WatchSummary

/**
 * The part of a summary the watch tile and complication show: the attention clones, their
 * titles and the counts. A change here syncs to the watch urgently. Any other change (a host
 * agent activity line, an op's percent) syncs without urgency, and the Data Layer batches it.
 */
data class Glance(val attention: List<String>, val titles: List<String>, val counts: FleetCounts) {
    companion object {
        fun of(summary: WatchSummary): Glance =
            Glance(summary.attention, summary.attentionClones().map { it.displayTitle }, summary.counts())
    }
}

/**
 * Decides which summaries go to the `/rmng/summary` data item. The server sends one summary on
 * connect and one per change, about once a second while a host agent works. A summary whose
 * JSON equals the last one pushed is skipped. The first summary a pusher sees always goes,
 * so a push that failed before a service restart is repaired.
 */
class SummaryPusher {
    private var lastJson: String? = null
    private var lastGlance: Glance? = null

    /** A push to make. [urgent] when the glance changed. Report success with [pushed]. */
    data class Push(val json: String, val glance: Glance, val urgent: Boolean)

    fun decide(summary: WatchSummary, json: String): Push? {
        if (json == lastJson) return null
        val glance = Glance.of(summary)
        return Push(json, glance, urgent = glance != lastGlance)
    }

    fun pushed(push: Push) {
        lastJson = push.json
        lastGlance = push.glance
    }
}
