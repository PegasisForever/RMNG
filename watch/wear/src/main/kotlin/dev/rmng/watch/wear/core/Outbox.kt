package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.RelayCodec
import dev.rmng.watch.shared.RmngHttpException
import dev.rmng.watch.shared.SendVia
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

/**
 * Where one message the operator sent from the watch stands. UNSURE: the request timed out
 * after it may have reached the server, so the text may already be typed. Its echo still
 * turns it SENT.
 */
enum class SendStage { SENDING, SENT, FAILED, UNSURE }

/** How a send that threw ended, and the line the bubble shows about it. */
data class SendFailure(val unsure: Boolean, val reason: String) {
    companion object {
        /**
         * A timeout after the request went out (the watch's relay limit, the phone's 504, an
         * OkHttp call or read timeout) is UNSURE. A timed out connect, a refusal and every
         * other error are failures. The reason is the first line of the server's reply.
         */
        fun of(e: Throwable): SendFailure {
            val unsure = when (e) {
                is RmngHttpException -> e.status == RelayCodec.STATUS_RELAY_TIMEOUT
                is SocketTimeoutException -> e.message?.startsWith("failed to connect") != true
                is InterruptedIOException -> true
                else -> false
            }
            return SendFailure(unsure, reasonOf(e))
        }

        private fun reasonOf(e: Throwable): String {
            val text = if (e is RmngHttpException) {
                e.body.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.removePrefix("relay: ") ?: "HTTP ${e.status}"
            } else {
                e.message?.trim()?.takeIf { it.isNotEmpty() } ?: e.javaClass.simpleName
            }
            return Format.clip(text.replaceFirstChar { it.uppercaseChar() }, MAX_REASON)
        }

        private const val MAX_REASON = 120
    }
}

/**
 * One message sent from the watch, drawn as a green bubble at the end of the thread until the
 * server echoes it back as a record of its own, then under that record.
 */
data class PendingSend(
    /** The list key of its bubble: "send:<n>". The echoed record takes this key over. */
    val key: String,
    val text: String,
    /** Interrupt: priority now. */
    val now: Boolean = false,
    val stage: SendStage = SendStage.SENDING,
    /** "typed into tmux", "via Claude socket", once sent. */
    val label: String? = null,
    /** Why it failed, while [stage] is FAILED or UNSURE. */
    val error: String? = null,
    /** The key of the thread's last row when it was sent. Only later rows can be its echo. */
    val after: String? = null,
    /** The key of the record that echoes it, once the server sent it back. */
    val echo: String? = null,
)

/** A row of a thread, as [Outbox] matches echoes: [text] is set on the operator's own rows only. */
data class ThreadRow(val key: String, val text: String?)

/**
 * The operator's sends of one thread and how they match the server's echoes. Pure: the session
 * and chat screen states hold one each.
 */
data class Outbox(
    val sends: List<PendingSend> = emptyList(),
    private val next: Int = 1,
) {
    /** Adds [text] as a new send after [lastKey], the thread's newest row. Returns its key. */
    fun add(text: String, now: Boolean, lastKey: String?): Pair<Outbox, String> {
        val key = "send:$next"
        val send = PendingSend(key, text.trim(), now, after = lastKey)
        // Old echoed sends drop off: their records stay in the thread, only the label goes.
        val kept = (sends + send).let { all -> if (all.size <= MAX_SENDS) all else all.drop(all.size - MAX_SENDS) }
        return copy(sends = kept, next = next + 1) to key
    }

    fun sent(key: String, label: String): Outbox = update(key) { it.copy(stage = SendStage.SENT, label = label, error = null) }

    fun failed(key: String, reason: String): Outbox = update(key) { it.copy(stage = SendStage.FAILED, error = reason) }

    /** The send of [key] ended as [failure]: FAILED, or UNSURE when it may have been delivered. */
    fun ended(key: String, failure: SendFailure): Outbox =
        update(key) { it.copy(stage = if (failure.unsure) SendStage.UNSURE else SendStage.FAILED, error = failure.reason) }

    fun retrying(key: String): Outbox = update(key) { it.copy(stage = SendStage.SENDING, error = null) }

    fun remove(key: String): Outbox = copy(sends = sends.filterNot { it.key == key })

    operator fun get(key: String): PendingSend? = sends.firstOrNull { it.key == key }

    /**
     * Matches each send that is not echoed yet, oldest first, to the first operator row after
     * the row it was sent after (and after the previous send's echo) with the same text.
     */
    fun reconcile(rows: List<ThreadRow>): Outbox {
        if (sends.none { it.echo == null && it.stage != SendStage.FAILED }) return this
        val index = HashMap<String, Int>(rows.size)
        rows.forEachIndexed { i, r -> index[r.key] = i }
        val taken = sends.mapNotNullTo(HashSet()) { it.echo }
        var floor = -1
        val out = sends.map { s ->
            if (s.echo != null) {
                index[s.echo]?.let { floor = maxOf(floor, it) }
                return@map s
            }
            if (s.stage == SendStage.FAILED) return@map s
            val start = maxOf(floor, s.after?.let { index[it] } ?: -1) + 1
            val want = normalize(s.text)
            val hit = (start until rows.size).firstOrNull { i ->
                val r = rows[i]
                r.text != null && r.key !in taken && matches(want, normalize(r.text))
            } ?: return@map s
            taken += rows[hit].key
            floor = hit
            // An echo is proof of delivery even when the reply has not come back yet, or the
            // request timed out after all.
            val delivered = s.stage == SendStage.SENDING || s.stage == SendStage.UNSURE
            s.copy(echo = rows[hit].key, stage = if (delivered) SendStage.SENT else s.stage, error = if (delivered) null else s.error)
        }
        return copy(sends = out)
    }

    /**
     * Lays the sends into the thread: an echoed row wears its send's key (so the bubble that
     * landed stays the same list item), and sends not echoed yet follow the last row.
     */
    fun <T> layout(rows: List<T>, keyOf: (T) -> String, rekey: (T, PendingSend) -> T, pending: (PendingSend) -> T): List<T> {
        if (sends.isEmpty()) return rows
        val byEcho = sends.filter { it.echo != null }.associateBy { it.echo!! }
        val laid = rows.map { r -> byEcho[keyOf(r)]?.let { rekey(r, it) } ?: r }
        return laid + sends.filter { it.echo == null }.map(pending)
    }

    private fun update(key: String, f: (PendingSend) -> PendingSend): Outbox = copy(sends = sends.map { if (it.key == key) f(it) else it })

    companion object {
        const val MAX_SENDS = 6

        /** What the bubble says under it once delivered. */
        fun label(via: SendVia?): String = when (via) {
            SendVia.TMUX -> "typed into tmux"
            SendVia.SOCKET -> "via Claude socket"
            null -> "sent"
        }

        private const val OPERATOR_PREFIX = "[From the operator, via RMNG]"
        private val spaces = Regex("\\s+")

        fun normalize(text: String): String = text.trim().removePrefix(OPERATOR_PREFIX).trim().replace(spaces, " ")

        /** Equal, or the echo is the send clipped with "…". */
        private fun matches(sent: String, echo: String): Boolean {
            if (sent == echo) return true
            val cut = echo.removeSuffix("…").trimEnd()
            return echo.endsWith("…") && cut.length >= MIN_CLIP && sent.startsWith(cut)
        }

        private const val MIN_CLIP = 12
    }
}
