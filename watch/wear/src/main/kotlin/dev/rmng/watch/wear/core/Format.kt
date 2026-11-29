package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.SessionCounts
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.shared.ToolInFlight
import java.time.OffsetDateTime
import kotlin.math.roundToInt

/** Short display strings for a small round screen. Pure, so the JVM tests cover them. */
object Format {
    const val SEP = " · "

    /** "now", "45s", "3m", "2h", "4d" since [thenMs]. */
    fun ago(nowMs: Long, thenMs: Long): String {
        val s = ((nowMs - thenMs) / 1000).coerceAtLeast(0)
        return when {
            s < 10 -> "now"
            s < 60 -> "${s}s"
            s < 3600 -> "${s / 60}m"
            s < 86_400 -> "${s / 3600}h"
            else -> "${s / 86_400}d"
        }
    }

    /** How long ago, in words for a status line: "now", "40 s", "4 min", "2 h", "3 d". */
    fun agoWords(nowMs: Long, thenMs: Long): String {
        val s = ((nowMs - thenMs) / 1000).coerceAtLeast(0)
        return when {
            s < 10 -> "now"
            s < 60 -> "$s s"
            s < 3600 -> "${s / 60} min"
            s < 86_400 -> "${s / 3600} h"
            else -> "${s / 86_400} d"
        }
    }

    /** "12s", "3m 5s", "1h 2m". */
    fun duration(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> if (s % 60 == 0L) "${s / 60}m" else "${s / 60}m ${s % 60}s"
            else -> if (s % 3600 / 60 == 0L) "${s / 3600}h" else "${s / 3600}h ${s % 3600 / 60}m"
        }
    }

    /** "resets in 2d 4h" for an ISO 8601 time, "resets soon" once it is past, null when unparsable. */
    fun resetsIn(nowMs: Long, iso: String?): String? {
        val at = iso?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() } ?: return null
        val mins = (at - nowMs) / 60_000
        return when {
            mins <= 0 -> "resets soon"
            mins < 60 -> "resets in ${mins}m"
            mins < 1440 -> if (mins % 60 == 0L) "resets in ${mins / 60}h" else "resets in ${mins / 60}h ${mins % 60}m"
            else -> if (mins % 1440 / 60 == 0L) "resets in ${mins / 1440}d" else "resets in ${mins / 1440}d ${mins % 1440 / 60}h"
        }
    }

    /** "38%", or "n/a" when the server has no reading. */
    fun pct(p: Double?): String = if (p == null) "n/a" else "${p.roundToInt()}%"

    /** "2 busy, 1 waiting", leaving out zero counts. Null when there is nothing to count. */
    fun sessionCounts(c: SessionCounts?): String? {
        if (c == null) return null
        val parts = buildList {
            if (c.waiting > 0) add("${c.waiting} waiting")
            if (c.busy > 0) add("${c.busy} busy")
            if (c.idle > 0) add("${c.idle} idle")
        }
        return parts.joinToString(", ").ifEmpty { null }
    }

    /** [attention]: the clone is in the summary's `attention` list (see [FleetModel.dot]). */
    fun stateLabel(row: CloneRow, attention: Boolean): String = when {
        attention -> "Needs you"
        else -> when (row.state) {
            CloneState.WORKING -> "Working"
            CloneState.IDLE -> "Idle"
            CloneState.OFFLINE -> "Offline"
            CloneState.UNKNOWN -> "No reading"
        }
    }

    /** The second line of a fleet row: ticket, then the host agent activity or the session counts. */
    fun cloneSubtitle(row: CloneRow, attention: Boolean): String {
        val activity = row.host.activity?.takeIf { row.host.busy && it.isNotBlank() }
        val parts = buildList {
            row.ticket?.takeIf { it.isNotBlank() }?.let { add(it) }
            when {
                activity != null -> add(activity)
                sessionCounts(row.sessions) != null -> add(sessionCounts(row.sessions)!!)
                else -> add(stateLabel(row, attention))
            }
            if (row.muted) add("muted")
        }
        return parts.joinToString(SEP)
    }

    fun agentLabel(agent: Agent): String = when (agent) {
        Agent.CLAUDE -> "Claude"
        Agent.CODEX -> "Codex"
        Agent.CURSOR -> "Cursor"
        Agent.UNKNOWN -> "Agent"
    }

    fun sessionStatus(s: AgentSession): String = when (s.status) {
        SessionStatus.BUSY -> "Busy"
        SessionStatus.WAITING -> s.waitingFor?.let { "Waiting: $it" } ?: "Waiting"
        SessionStatus.IDLE -> "Idle"
        SessionStatus.SHELL -> "Shell"
        SessionStatus.UNKNOWN -> "Unknown"
    }

    /** "Bash: cargo test (12s)". */
    fun toolLine(tool: ToolInFlight): String {
        val input = tool.input?.trim()?.takeIf { it.isNotEmpty() }?.let { ": " + clip(it, 60) } ?: ""
        val time = tool.runningForSeconds?.let { " (${duration(it)})" } ?: ""
        return tool.name + input + time
    }

    /** Cuts [s] to [max] chars with "…". */
    fun clip(s: String, max: Int): String = if (s.length <= max) s else s.take(max - 1).trimEnd() + "…"

    /** The host part of a URL, for status lines. */
    fun host(url: String): String = url.substringAfter("://").substringBefore('/')
}
