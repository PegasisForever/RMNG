package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.shared.WatchSummary

/** The status dot of a fleet row. Attention wins over the state. */
enum class Dot { UNREAD, WORKING, IDLE, OFFLINE, UNKNOWN }

/** The status dot of a session card. */
enum class SessionDot { BUSY, WAITING, IDLE, OTHER }

object FleetModel {
    /**
     * The dot of [row]. [attention] is whether the clone is in the summary's `attention` list:
     * only those are rose, so the rose rows are the ones the "need you" count counts. An unread
     * sub clone or muted clone shows its state.
     */
    fun dot(row: CloneRow, attention: Boolean): Dot = when {
        attention -> Dot.UNREAD
        else -> when (row.state) {
            CloneState.WORKING -> Dot.WORKING
            CloneState.IDLE -> Dot.IDLE
            CloneState.OFFLINE -> Dot.OFFLINE
            CloneState.UNKNOWN -> Dot.UNKNOWN
        }
    }

    fun sessionDot(s: AgentSession): SessionDot = when (s.status) {
        SessionStatus.BUSY -> SessionDot.BUSY
        SessionStatus.WAITING -> SessionDot.WAITING
        SessionStatus.IDLE -> SessionDot.IDLE
        else -> SessionDot.OTHER
    }

    /**
     * Fleet rows: attention clones first (in `attention` order), then working ones, then the
     * rest, each group in server order.
     */
    /**
     * The header and tile counts, one group per clone: attention clones count only as
     * attention, so the four numbers add up to the fleet. (The shared [WatchSummary.counts]
     * counts an idle attention clone as idle too.)
     */
    fun groups(summary: WatchSummary): FleetGroups {
        val attention = summary.attention.toSet()
        val rest = summary.clones.filter { it.id !in attention }
        return FleetGroups(
            attention = summary.attentionClones().size,
            working = rest.count { it.state == CloneState.WORKING },
            idle = rest.count { it.state == CloneState.IDLE || it.state == CloneState.UNKNOWN },
            offline = rest.count { it.state == CloneState.OFFLINE },
        )
    }

    fun rows(summary: WatchSummary): List<CloneRow> {
        val attention = summary.attentionClones()
        val ids = attention.mapTo(HashSet()) { it.id }
        val rest = summary.clones.filter { it.id !in ids }
        return attention + rest.filter { it.state == CloneState.WORKING } + rest.filter { it.state != CloneState.WORKING }
    }
}

/** Disjoint fleet counts: every clone is in exactly one group. */
data class FleetGroups(val attention: Int, val working: Int, val idle: Int, val offline: Int) {
    val total: Int get() = attention + working + idle + offline

    companion object {
        val EMPTY = FleetGroups(0, 0, 0, 0)
    }
}

/**
 * The first clone that needs the operator, in `attention` order: the one the complication names
 * and opens on a tap.
 */
data class AttentionLead(
    val id: String,
    /** The clone's display title, as the fleet list shows it. */
    val title: String,
    /** The clone has exactly one waiting session, which a tap opens too (DeepLink.EXTRA_OPEN_WAITING). */
    val oneWaiting: Boolean,
) {
    companion object {
        /**
         * The fleet list's first row when it needs the operator. The complication, the tile and
         * the app's deep links all pick the clone to open here.
         */
        fun of(summary: WatchSummary): AttentionLead? =
            summary.attentionClones().firstOrNull()?.let { AttentionLead(it.id, it.displayTitle, it.sessions?.waiting == 1) }
    }
}

/**
 * What the tile and the complication show, projected from the cached summary. Equal models
 * render the same, so a changed summary that leaves this equal needs no surface update.
 */
data class GlanceModel(
    val hasData: Boolean,
    val attention: Int,
    val working: Int,
    val idle: Int,
    /** Top level clones. */
    val total: Int,
    /** Up to [MAX_TITLES] attention clone titles. */
    val titles: List<String>,
    /** The tile's ring and counts line: one group per clone. */
    val groups: FleetGroups = FleetGroups.EMPTY,
    /** Null when no clone needs the operator. */
    val lead: AttentionLead? = null,
) {
    /** The part the complication shows: the groups, and the clone it names and opens. */
    val complicationKey: List<Any?> get() = listOf(hasData, groups, lead)

    /** Clones that are not offline: the range of the ranged value complication. */
    val live: Int get() = groups.total - groups.offline

    companion object {
        const val MAX_TITLES = 3
        const val TITLE_CHARS = 22

        val EMPTY = GlanceModel(false, 0, 0, 0, 0, emptyList())

        fun of(summary: WatchSummary?): GlanceModel {
            if (summary == null) return EMPTY
            val counts = summary.counts()
            val attention = summary.attentionClones()
            return GlanceModel(
                hasData = true,
                attention = counts.attention,
                working = counts.working,
                idle = counts.idle,
                total = summary.clones.count { it.parent == null },
                titles = attention.take(MAX_TITLES).map { Format.clip(it.displayTitle, TITLE_CHARS) },
                groups = FleetModel.groups(summary),
                lead = AttentionLead.of(summary),
            )
        }
    }
}

/**
 * How a change of the [GlanceModel] reaches the complication. The complications guide asks for
 * one push per 5 minutes on average, so only a change in who needs the operator goes out at once.
 */
enum class ComplicationPush {
    NONE,

    /**
     * At once: whether there is a summary at all, the attention count, or the first clone that
     * needs the operator changed.
     */
    NOW,

    /**
     * Within the limit of one push per 5 minutes: only the working, idle and offline split, or
     * the first clone's title or waiting session, changed.
     */
    LIMITED,
    ;

    companion object {
        fun of(before: GlanceModel?, after: GlanceModel): ComplicationPush = when {
            before == null ||
                after.hasData != before.hasData ||
                after.groups.attention != before.groups.attention ||
                after.lead?.id != before.lead?.id -> NOW
            after.complicationKey != before.complicationKey -> LIMITED
            else -> NONE
        }
    }
}
