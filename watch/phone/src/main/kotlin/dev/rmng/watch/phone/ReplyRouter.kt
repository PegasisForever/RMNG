package dev.rmng.watch.phone

import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.shared.RmngHttpException
import dev.rmng.watch.shared.SessionStatus

/** Where a notification reply went. */
sealed interface ReplyTarget {
    data class Session(val session: AgentSession) : ReplyTarget
    /** The clone's host agent (pi-web assistant) chat. */
    data object HostAgent : ReplyTarget
}

/**
 * Sends a notification reply to the clone's agent session that most likely raised the
 * attention, else to its host agent chat.
 */
object ReplyRouter {
    /**
     * The session a reply goes to, or null for the host agent. Only sessions that take
     * messages count. An idle session wins over a busy one, and a busy one over one with no
     * status reading. Within a status the newest status change wins, then the newest start.
     *
     * A waiting session never gets a reply: it sits in a permission prompt, a question menu or
     * a dialog, where typed text and Enter can pick a menu option. A shell session never gets
     * one either: the text would run as a shell command.
     */
    fun pick(sessions: List<AgentSession>): AgentSession? = sessions
        .filter { it.canSend && rank(it.status) != null }
        .sortedWith(
            compareBy<AgentSession> { rank(it.status) }
                .thenByDescending { it.since ?: Long.MIN_VALUE }
                .thenByDescending { it.startedAt ?: Long.MIN_VALUE },
        )
        .firstOrNull()

    private fun rank(status: SessionStatus): Int? = when (status) {
        SessionStatus.IDLE -> 0
        SessionStatus.BUSY -> 1
        SessionStatus.UNKNOWN -> 2
        SessionStatus.WAITING, SessionStatus.SHELL -> null
    }

    /**
     * Sends [text] (priority "next") to the session [pick] chooses, else to the host agent chat.
     * A server without the sessions routes (404 or 405 on the list), a session that died or
     * stopped taking messages in between, and a Codex with a tool call open (404 or 409 on the
     * send) fall back to the host agent.
     * Any other error on the list propagates, and so the notification says "Not sent": a 503
     * means the server could not read the clone, and the reply must not go to the host agent
     * in place of the session that asked.
     */
    suspend fun deliver(api: RmngApi, clone: String, text: String): ReplyTarget {
        val sessions = try {
            api.sessions(clone)
        } catch (e: RmngHttpException) {
            if (e.status != 404 && e.status != 405) throw e
            emptyList()
        }
        val session = pick(sessions)
        if (session != null) {
            try {
                api.sendToSession(clone, session.id, text, now = false)
                return ReplyTarget.Session(session)
            } catch (e: RmngHttpException) {
                if (e.status != 404 && e.status != 409) throw e
            }
        }
        api.sendChat(clone, text)
        return ReplyTarget.HostAgent
    }
}
