package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.ChatMessage
import dev.rmng.watch.shared.ChatRole
import dev.rmng.watch.shared.ChatSnapshot
import dev.rmng.watch.shared.RecKind
import dev.rmng.watch.shared.SendVia
import dev.rmng.watch.shared.SessionEvent
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.shared.SessionView

/** The state of one live event stream. */
enum class Link { CONNECTING, LIVE, RETRYING, ENDED }

/** The session screen state. Events and stream failures fold into it through the functions below. */
data class SessionUi(
    val view: SessionView = SessionView.EMPTY,
    val link: Link = Link.CONNECTING,
    /** Why the stream is down, while [link] is RETRYING or ENDED. */
    val error: String? = null,
    /** A short confirmation or failure of the last action, such as "Sent". */
    val notice: String? = null,
    val sending: Boolean = false,
    /** Keys of tool rows whose result is shown. */
    val expanded: Set<String> = emptySet(),
    /** What the operator sent from the watch, matched to its echoes. */
    val outbox: Outbox = Outbox(),
    /**
     * Keys of rows that arrived as live records: they slide in, and assistant text types out.
     * Rows from a snapshot (the first one, or one after a reconnect) are backfill and never do.
     */
    val fresh: Set<String> = emptySet(),
) {
    val lines: List<Line> by lazy { Transcript.lines(view.records, busy = view.session?.status == SessionStatus.BUSY) }

    /** The transcript with the operator's sends laid in: what the screen draws. */
    val rows: List<Line> by lazy {
        outbox.layout(
            lines,
            keyOf = { it.key },
            rekey = { line, send -> (line as? Line.Prompt)?.copy(key = send.key, send = send) ?: line },
            pending = { send -> Line.Prompt(send.key, send.text, operator = true, sidechain = false, agent = null, send = send) },
        )
    }

    fun onEvent(e: SessionEvent): SessionUi {
        val next = when (e) {
            SessionEvent.Gone -> copy(view = view.apply(e), link = Link.ENDED, error = "The session ended")
            else -> copy(view = view.apply(e), link = Link.LIVE, error = null)
        }
        val arrived = if (e is SessionEvent.Record) {
            val before = lines.mapTo(HashSet()) { it.key }
            next.lines.map { it.key }.filter { it !in before }
        } else {
            emptyList()
        }
        return next.copy(
            fresh = if (arrived.isEmpty()) fresh else (fresh + arrived).let { if (it.size <= MAX_FRESH) it else it.drop(it.size - MAX_FRESH).toSet() },
            outbox = next.outbox.reconcile(next.lines.map { it.threadRow() }),
        )
    }

    /** The stream failed and will reconnect. A 404 ends it: the session is gone. */
    fun onFailure(status: Int?, message: String): SessionUi =
        if (status == 404) copy(link = Link.ENDED, error = "Session not found") else copy(link = Link.RETRYING, error = message)

    fun toggle(key: String): SessionUi = copy(expanded = if (key in expanded) expanded - key else expanded + key)

    /** Puts [text] in the outbox, after the newest row. Returns the state and the send's key. */
    fun send(text: String, now: Boolean): Pair<SessionUi, String> {
        val (box, key) = outbox.add(text, now, lines.lastOrNull()?.key)
        return copy(outbox = box.reconcile(lines.map { it.threadRow() })) to key
    }

    fun sent(key: String, via: SendVia?): SessionUi = copy(outbox = outbox.sent(key, Outbox.label(via)))
    fun failed(key: String, reason: String): SessionUi = copy(outbox = outbox.failed(key, reason))
    fun ended(key: String, failure: SendFailure): SessionUi = copy(outbox = outbox.ended(key, failure))
    fun retrying(key: String): SessionUi = copy(outbox = outbox.retrying(key))

    /** The row of [key] if it is new assistant text of the main thread: what auto read speaks. */
    fun freshSaid(key: String): Line.Said? =
        (lines.lastOrNull { it.key == key } as? Line.Said)?.takeIf { !it.sidechain && it.text.isNotBlank() && key in fresh }

    companion object {
        const val MAX_FRESH = 120

        /**
         * The text to read aloud for a live event: new main-thread assistant text. Snapshots are
         * backfill, so they are never read.
         */
        fun autoReadText(e: SessionEvent): String? {
            val rec = (e as? SessionEvent.Record)?.rec ?: return null
            return rec.x.takeIf { rec.k == RecKind.ASSISTANT && !rec.sc && it.isNotBlank() }
        }
    }
}

private fun Line.threadRow(): ThreadRow =
    ThreadRow(key, (this as? Line.Prompt)?.takeIf { it.operator && !it.sidechain && it.send == null }?.text)

/** One message of the host agent thread, keyed so a send and its echo share one list item. */
data class ChatRow(val key: String, val role: ChatRole, val text: String, val send: PendingSend? = null)

/** The host agent chat state, for the clone and host chat screens. */
data class ChatUi(
    val chat: ChatSnapshot? = null,
    val link: Link = Link.CONNECTING,
    val error: String? = null,
    val notice: String? = null,
    val sending: Boolean = false,
    val outbox: Outbox = Outbox(),
    /** Keys of assistant messages that arrived after the first snapshot: they type out. */
    val fresh: Set<String> = emptySet(),
) {
    /** The messages as rows. User messages key by text and count, so a pending id becoming a real one keeps the key. */
    val rows: List<ChatRow> by lazy {
        outbox.layout(
            keyedRows(chat?.messages.orEmpty()),
            keyOf = { it.key },
            rekey = { row, send -> row.copy(key = send.key, send = send) },
            pending = { send -> ChatRow(send.key, ChatRole.USER, send.text, send) },
        )
    }

    fun onSnapshot(s: ChatSnapshot): ChatUi {
        val next = copy(chat = s, link = Link.LIVE, error = null)
        val old = chat?.let { keyedRows(it.messages).mapTo(HashSet()) { r -> r.key } }
        val rowsNow = keyedRows(s.messages)
        val arrived = if (old == null) emptyList() else rowsNow.filter { it.role == ChatRole.ASSISTANT && it.key !in old }.map { it.key }
        return next.copy(
            fresh = if (arrived.isEmpty()) fresh else (fresh + arrived).let { if (it.size <= SessionUi.MAX_FRESH) it else it.drop(it.size - SessionUi.MAX_FRESH).toSet() },
            outbox = outbox.reconcile(rowsNow.map { ThreadRow(it.key, it.text.takeIf { _ -> it.role == ChatRole.USER }) }),
        )
    }

    fun onFailure(message: String): ChatUi = copy(link = Link.RETRYING, error = message)

    fun send(text: String): Pair<ChatUi, String> {
        val rowsNow = keyedRows(chat?.messages.orEmpty())
        val (box, key) = outbox.add(text, now = false, lastKey = rowsNow.lastOrNull()?.key)
        return copy(outbox = box) to key
    }

    fun sent(key: String): ChatUi = copy(outbox = outbox.sent(key, HOST_LABEL))
    fun failed(key: String, reason: String): ChatUi = copy(outbox = outbox.failed(key, reason))
    fun ended(key: String, failure: SendFailure): ChatUi = copy(outbox = outbox.ended(key, failure))
    fun retrying(key: String): ChatUi = copy(outbox = outbox.retrying(key))

    companion object {
        const val HOST_LABEL = "to the host agent"

        fun keyedRows(messages: List<ChatMessage>): List<ChatRow> {
            val seen = HashMap<String, Int>()
            return messages.map { m ->
                val key = if (m.role == ChatRole.USER) {
                    val base = "u:" + Outbox.normalize(m.text).hashCode()
                    "$base:" + seen.merge(base, 1, Int::plus)
                } else {
                    "m:" + m.id
                }
                ChatRow(key, m.role, m.text)
            }
        }
    }
}
