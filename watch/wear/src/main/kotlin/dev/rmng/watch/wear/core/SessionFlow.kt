package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.SessionStatus

/** The sessions on either side of one session in its clone's list. Null at an end. */
data class Neighbors(val previous: AgentSession?, val next: AgentSession?) {
    companion object {
        val NONE = Neighbors(null, null)
    }
}

/**
 * The order the sessions list shows a clone's sessions in, and how an open session moves to
 * the one before or after it.
 */
object SessionFlow {
    /**
     * The list's sessions, one per id. Two processes can share a session id (a resumed session
     * still running in another pane): the first, as the server sorts them, stays.
     */
    fun order(sessions: List<AgentSession>?): List<AgentSession>? = sessions?.distinctBy { it.id }

    /** The sessions before and after [sid] in [order]. The list never wraps around. */
    fun neighbors(order: List<AgentSession>?, sid: String): Neighbors {
        val list = order ?: return Neighbors.NONE
        val i = list.indexOfFirst { it.id == sid }
        if (i < 0) return Neighbors.NONE
        return Neighbors(list.getOrNull(i - 1), list.getOrNull(i + 1))
    }

    /**
     * The index of [sid]'s card in the sessions list: after the head, and after the error line
     * when the list shows one over its cards. Null when the list has no card for [sid].
     */
    fun sessionItemIndex(sessions: List<AgentSession>?, error: String?, sid: String): Int? {
        val i = order(sessions)?.indexOfFirst { it.id == sid }?.takeIf { it >= 0 } ?: return null
        return 1 + (if (error != null) 1 else 0) + i
    }

    /**
     * The first line of the card that peeks in as the crown pulls toward [s], the session that
     * way in [order]: "Next · Busy · 4 min", or "Previous · Waiting". With more than two
     * sessions it gives the place instead, "Next · 3 of 5": the dot already shows the state.
     * [short] is for a card too narrow for that: "Next · Busy", or "Next" alone.
     */
    fun peekLabel(order: List<AgentSession>?, s: AgentSession, toNext: Boolean, now: Long, short: Boolean = false): String {
        val way = if (toNext) "Next" else "Previous"
        val list = order.orEmpty()
        val i = list.indexOfFirst { it.id == s.id }
        if (list.size > 2 && i >= 0) return if (short) way else way + Format.SEP + "${i + 1} of ${list.size}"
        val state = when (s.status) {
            SessionStatus.BUSY -> "Busy"
            SessionStatus.WAITING -> "Waiting"
            SessionStatus.IDLE -> "Idle"
            SessionStatus.SHELL -> "Shell"
            SessionStatus.UNKNOWN -> null
        }
        val ago = s.since?.takeIf { !short && s.status != SessionStatus.WAITING }?.let { Format.agoWords(now, it) }?.takeIf { it != "now" }
        return listOfNotNull(way, state, ago).joinToString(Format.SEP)
    }
}
