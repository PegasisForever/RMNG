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
) {
    /** The part the complication shows: the attention count, and working over live clones. */
    val complicationKey: List<Int> get() = listOf(attention, total, groups.working, live)

    /** Clones that are not offline: the range of the ranged value complication. */
    val live: Int get() = groups.total - groups.offline

    companion object {
        const val MAX_TITLES = 3
        const val TITLE_CHARS = 22

        val EMPTY = GlanceModel(false, 0, 0, 0, 0, emptyList())

        fun of(summary: WatchSummary?): GlanceModel {
            if (summary == null) return EMPTY
            val counts = summary.counts()
            return GlanceModel(
                hasData = true,
                attention = counts.attention,
                working = counts.working,
                idle = counts.idle,
                total = summary.clones.count { it.parent == null },
                titles = summary.attentionClones().take(MAX_TITLES).map { Format.clip(it.displayTitle, TITLE_CHARS) },
                groups = FleetModel.groups(summary),
            )
        }
    }
}

/** How a change of the [GlanceModel] reaches the complication. */
enum class ComplicationPush {
    NONE,

    /** At once: the attention count, or whether there is a summary at all, changed. */
    NOW,

    /** Within the once a minute limit: only the working arc changed. */
    LIMITED,
    ;

    companion object {
        fun of(before: GlanceModel?, after: GlanceModel): ComplicationPush = when {
            before == null || after.hasData != before.hasData || after.attention != before.attention -> NOW
            after.complicationKey != before.complicationKey -> LIMITED
            else -> NONE
        }
    }
}
