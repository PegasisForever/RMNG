package dev.rmng.watch.phone

import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.FleetCounts
import dev.rmng.watch.shared.WatchSummary

/** What one clone's segment on the fleet ring shows, in the ring's order. */
enum class RingKind { ATTENTION, WORKING, IDLE, UNKNOWN, OFFLINE }

data class RingClone(val id: String, val title: String, val kind: RingKind)

/**
 * The fleet as the phone's hero ring draws it: one segment per clone, grouped by [RingKind]
 * (attention first), plus the counts under the ring. Unlike [WatchSummary.counts], a clone
 * counts once: one that needs the operator is not also idle or offline, so the counts add up
 * to the segments. Idle includes no reading. [savedAt] is epoch ms of the summary.
 */
data class FleetSnapshot(val clones: List<RingClone>, val counts: FleetCounts, val savedAt: Long? = null) {
    /** The clones that want the operator, in ring order. */
    val attention: List<String> get() = clones.filter { it.kind == RingKind.ATTENTION }.map { it.id }

    companion object {
        fun of(summary: WatchSummary, savedAt: Long? = null): FleetSnapshot {
            val attention = summary.attention.toSet()
            val clones = summary.clones
                .map { RingClone(it.id, it.displayTitle, kindOf(it, it.id in attention)) }
                .sortedBy { it.kind.ordinal }
            val counts = FleetCounts(
                attention = clones.count { it.kind == RingKind.ATTENTION },
                working = clones.count { it.kind == RingKind.WORKING },
                idle = clones.count { it.kind == RingKind.IDLE || it.kind == RingKind.UNKNOWN },
                offline = clones.count { it.kind == RingKind.OFFLINE },
            )
            return FleetSnapshot(clones, counts, savedAt)
        }

        fun kindOf(clone: CloneRow, attention: Boolean): RingKind = when {
            attention -> RingKind.ATTENTION
            clone.state == CloneState.WORKING -> RingKind.WORKING
            clone.state == CloneState.IDLE -> RingKind.IDLE
            clone.state == CloneState.OFFLINE -> RingKind.OFFLINE
            else -> RingKind.UNKNOWN
        }
    }
}

/**
 * Which clones get a notification when the stream (re)connects: those in the summary's
 * attention list with no attention notification showing that the operator has not dismissed.
 * An attention edge while the phone was disconnected sends no event, so this is the only way
 * such a clone is notified.
 */
object Backfill {
    /** At most this many notifications per reconnect. The rest stay in the feed only through later events. */
    const val MAX = 6

    fun plan(attention: List<CloneRow>, showing: Set<String>, dismissed: Set<String>): List<CloneRow> =
        attention.filter { it.id !in showing && it.id !in dismissed }.take(MAX)
}

/**
 * Whether an attention notification decided before a network wait may still go up after it.
 * Notifications of clones that leave the attention list are cancelled when the list changes, so
 * one posted after its clone left would stay up. [before] and [now] are the attention lists of
 * the last summary before and after the wait, null when the connection has no summary yet.
 */
object AttentionGate {
    /**
     * False only when [clone] was in [before] and is not in [now]. A clone that was not in
     * [before], such as an attention event whose summary the server's stream dropped, posts as
     * the event says.
     */
    fun stillWanted(clone: String, before: List<String>?, now: List<String>?): Boolean =
        before?.contains(clone) != true || now?.contains(clone) != false
}
