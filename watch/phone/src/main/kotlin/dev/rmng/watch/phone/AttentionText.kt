package dev.rmng.watch.phone

import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AttentionEvent
import dev.rmng.watch.shared.FleetCounts
import dev.rmng.watch.shared.RmngHttpException
import kotlinx.coroutines.TimeoutCancellationException

/** The words of the attention notifications and the stream status. No Android types here. */
object AttentionText {
    /** The person name of the operator's own lines in a MessagingStyle notification. */
    const val ME = "You"

    /** The person name of status lines (sent, failed) in a notification. */
    const val RMNG = "RMNG"

    /**
     * The first reply choice. A Pixel Watch double pinch sends the first Smart Reply of an
     * alerting notification, so the first choice sends no text: it selects the clone on every
     * open desk, which also clears its `unread`.
     */
    const val DESK_CHOICE = "Show on desk"

    /** The second reply choice. It marks the clone seen and sends no text. */
    const val SEEN_CHOICE = "Mark seen"

    /** The reply choices offered on the phone and the watch. */
    val CHOICES = listOf(DESK_CHOICE, SEEN_CHOICE, "continue", "yes", "stop")

    /** Whether a reply is [DESK_CHOICE], picked or typed, which shows the clone on the desk instead of sending. */
    fun showsOnDesk(reply: String?): Boolean = reply?.trim().equals(DESK_CHOICE, ignoreCase = true)

    /** Whether a reply is [SEEN_CHOICE], picked or typed, which marks the clone seen instead of sending. */
    fun marksSeen(reply: String?): Boolean = reply?.trim().equals(SEEN_CHOICE, ignoreCase = true)

    /** The notification tag of a clone's attention notification. */
    fun tag(clone: String): String = "clone:$clone"

    /** The clone id of an attention notification tag, or null for another tag. */
    fun cloneOfTag(tag: String?): String? = tag?.takeIf { it.startsWith("clone:") }?.removePrefix("clone:")

    /** Keeps a dismissal on the phone and on the watch in step. */
    fun dismissalId(clone: String): String = "clone-$clone"

    fun cloneName(id: String, title: String?): String = title?.trim()?.takeIf { it.isNotEmpty() } ?: id

    fun title(event: AttentionEvent): String = "${cloneName(event.id, event.title)} stopped working"

    /**
     * The notification's message, sized for a watch: the server's [brief] of the clone's last
     * words, else those words cut by [short], else what happened to the clone, as the web app
     * says it.
     */
    fun body(event: AttentionEvent, brief: String? = null): String =
        brief?.trim()?.takeIf { it.isNotEmpty() }
            ?: event.lastSaid?.trim()?.takeIf { it.isNotEmpty() }?.let(::short)
            ?: if (event.offline) "The clone went offline." else "The clone is now idle."

    /** The most a watch shows of a message at a glance, as the server's `brief` rule counts it. */
    const val SHORT_MAX = 140

    /**
     * [text] for a watch screen. Text of at most [SHORT_MAX] characters stays as it is, as the
     * server sends it without a brief. Longer text loses its code blocks, code ticks and
     * markdown marks, and its lines are joined. If it is still too long, it keeps its first
     * sentence, or as many words as fit, and ends in an ellipsis.
     */
    fun short(text: String): String {
        val trimmed = text.trim()
        if (trimmed.length <= SHORT_MAX) return trimmed
        val plain = text
            .replace(CODE_BLOCK, " ")
            .lines()
            .joinToString(" ") { it.trim().replace(LINE_MARK, "") }
            .replace("**", "")
            .replace("__", "")
            .replace("`", "")
            .replace(SPACES, " ")
            .trim()
            .ifEmpty { text.replace(SPACES, " ").trim() }
        if (plain.length <= SHORT_MAX) return plain
        val sentence = SENTENCE_END.find(plain)?.let { plain.substring(0, it.range.first + 1) }
        if (sentence != null && sentence.length < SHORT_MAX) return "$sentence…"
        val cut = plain.substring(0, SHORT_MAX - 1)
        val words = cut.substringBeforeLast(' ', missingDelimiterValue = cut).trimEnd(',', ';', ':', ' ')
        return "${words.ifEmpty { cut }}…"
    }

    private val CODE_BLOCK = Regex("```[\\s\\S]*?(```|$)")
    private val LINE_MARK = Regex("^(#{1,6}|[-*•>]|\\d+[.)])\\s+")
    private val SPACES = Regex("\\s+")
    private val SENTENCE_END = Regex("[.!?](?=\\s)")

    fun agentName(agent: Agent): String = when (agent) {
        Agent.CLAUDE -> "Claude Code"
        Agent.CODEX -> "Codex"
        Agent.CURSOR -> "Cursor"
        Agent.UNKNOWN -> "the agent"
    }

    fun sent(target: ReplyTarget): String = when (target) {
        is ReplyTarget.Session -> "Sent to ${agentName(target.session.agent)}: ${target.session.displayTitle}"
        ReplyTarget.HostAgent -> "Sent to the host agent"
    }

    /**
     * "Not sent: HTTP 409 ..." and the like. [what] is "Not sent", "Not marked seen", "Not muted"
     * or [NOT_OPENED].
     */
    fun failed(what: String, error: Throwable): String = "$what: ${reason(error)}"

    /** The [failed] prefix of Open on watch. */
    const val NOT_OPENED = "Not opened on the watch"

    /** The failure of a reply whose time ran out during the send: the server may have the text. */
    const val MAYBE_NOT_SENT = "May not have been sent"

    /**
     * The line for an action whose time ran out, or null for none. A [reply] whose send went
     * through ([delivered]) ran out during the best-effort mark seen: its "Sent to" line stays
     * the last. One cut off during the send may still arrive, so it says [MAYBE_NOT_SENT].
     */
    fun timedOut(what: String, error: Throwable, reply: Boolean, delivered: Boolean): String? = when {
        reply && delivered -> null
        reply -> failed(MAYBE_NOT_SENT, error)
        else -> failed(what, error)
    }

    /** One short line for an error, for a notification or the status line. */
    fun reason(error: Throwable): String = when (error) {
        is RmngHttpException -> {
            val detail = error.body.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
            if (detail == null) "HTTP ${error.status}" else "HTTP ${error.status}, ${clip(detail, 100)}"
        }
        is TimeoutCancellationException -> "timed out"
        else -> clip(error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName, 120)
    }

    /** "2 need you, 3 working, 5 idle", plus ", 1 offline" when any is. */
    fun counts(c: FleetCounts): String = buildString {
        append("${c.attention} need you, ${c.working} working, ${c.idle} idle")
        if (c.offline > 0) append(", ${c.offline} offline")
    }

    /** How long ago [at] was at [now] (epoch ms), short: "now", "4 min", "2 h", "3 d". */
    fun ago(at: Long, now: Long): String {
        val s = ((now - at) / 1000).coerceAtLeast(0)
        return when {
            s < 45 -> "now"
            s < 3_600 -> "${((s + 30) / 60).coerceAtLeast(1)} min"
            s < 86_400 -> "${s / 3_600} h"
            else -> "${s / 86_400} d"
        }
    }

    /** How long a connection has been up: "12 s", "4 min", "2 h 13 min". */
    fun uptime(since: Long, now: Long): String {
        val s = ((now - since) / 1000).coerceAtLeast(0)
        return when {
            s < 60 -> "$s s"
            s < 3_600 -> "${s / 60} min"
            else -> "${s / 3_600} h ${(s % 3_600) / 60} min"
        }
    }

    /** The host of a server URL, for status lines: "box.tail1234.ts.net". */
    fun host(url: String): String = url.substringAfter("://").substringBefore('/')

    fun clip(s: String, max: Int): String = if (s.length <= max) s else s.take(max - 1) + "…"
}
