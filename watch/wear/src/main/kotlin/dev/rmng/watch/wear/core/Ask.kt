package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.SessionStatus

/** What a waiting session asks the operator, for the waiting card above the key row. */
data class Ask(
    /** "Waiting · question", "Waiting · permission prompt". */
    val eyebrow: String,
    /** The question, or "Allow Bash?" for a permission prompt. Null when the server gave none. */
    val question: String?,
    /** The numbered choices of a question, at most [MAX_OPTIONS]. */
    val options: List<String> = emptyList(),
    /** The command or path a permission prompt is about. */
    val detail: String? = null,
) {
    /** The eyebrow without "Waiting · ": "question", "permission prompt". */
    val kind: String get() = eyebrow.removePrefix(WAITING_PREFIX)

    companion object {
        const val MAX_OPTIONS = 4
        private const val WAITING_PREFIX = "Waiting · "
        private const val QUESTION_TOOL = "AskUserQuestion"

        /** Null unless [session] is waiting. */
        fun of(session: AgentSession?): Ask? {
            if (session == null || session.status != SessionStatus.WAITING) return null
            val pending = session.pending
            val waitingFor = session.waitingFor?.takeIf { it.isNotBlank() }
            if (pending != null && pending.tool == QUESTION_TOOL) {
                val parsed = pending.input?.let { parseQuestion(it) }
                return Ask("Waiting · question", parsed?.first ?: pending.input?.takeIf { parsed == null && !it.trimStart().startsWith("{") }, parsed?.second.orEmpty())
            }
            if (pending != null) {
                return Ask("Waiting · " + (waitingFor ?: "permission"), "Allow ${pending.tool}?", detail = pending.input?.takeIf { it.isNotBlank() })
            }
            return Ask("Waiting · " + (waitingFor ?: "input"), session.lastSaid?.takeIf { it.isNotBlank() }?.let { Format.clip(it, 160) })
        }

        private val questionField = Regex("\"question\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)")
        private val labelField = Regex("\"label\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")

        /**
         * The first question and its option labels from AskUserQuestion's input JSON. The hook
         * keeps only the first 400 characters, so a cut off string is read as far as it goes.
         */
        fun parseQuestion(input: String): Pair<String, List<String>>? {
            val q = questionField.find(input) ?: return null
            val question = unescape(q.groupValues[1]).trim().ifEmpty { return null }
            val rest = input.substring(q.range.last + 1)
            // The options of the first question only: stop at the next question.
            val scope = questionField.find(rest)?.let { rest.substring(0, it.range.first) } ?: rest
            val options = labelField.findAll(scope).map { unescape(it.groupValues[1]).trim() }.filter { it.isNotEmpty() }.take(MAX_OPTIONS).toList()
            return question to options
        }

        private fun unescape(s: String): String {
            val out = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c != '\\' || i + 1 >= s.length) {
                    out.append(c)
                    i++
                    continue
                }
                when (val n = s[i + 1]) {
                    'n' -> out.append(' ')
                    't' -> out.append(' ')
                    'u' -> {
                        val hex = s.substring(i + 2, minOf(i + 6, s.length))
                        hex.toIntOrNull(16)?.takeIf { hex.length == 4 }?.let { out.append(it.toChar()) }
                        i += 4
                    }
                    else -> out.append(n)
                }
                i += 2
            }
            return out.toString()
        }
    }
}
