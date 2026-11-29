package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.Rec
import dev.rmng.watch.shared.RecKind

/** Where a tool call stands, for the chip's glyph. */
enum class ToolState {
    /** No result yet and the session is still busy on it: a spinning arc. */
    RUNNING,

    /** Its result arrived: a check. */
    DONE,

    /** Its result reads as an error: a cross. */
    FAILED,

    /** No result, and the turn moved on or ended: a still dot. */
    STOPPED,
}

/** One row of the session transcript as the watch draws it. */
sealed interface Line {
    /** Stable across trims of the record list, for list keys and the expanded set. */
    val key: String

    /** Subagent (sidechain) row, drawn indented with its label. */
    val sidechain: Boolean

    /** The subagent label of a sidechain row. */
    val agent: String?

    /**
     * A user prompt. [operator] marks a prompt the operator typed. [send] is set on a message
     * sent from the watch: still on its way, or echoed back as this record.
     */
    data class Prompt(
        override val key: String,
        val text: String,
        val operator: Boolean,
        override val sidechain: Boolean,
        override val agent: String?,
        val send: PendingSend? = null,
    ) : Line

    /** Assistant text, in full. */
    data class Said(override val key: String, val text: String, override val sidechain: Boolean, override val agent: String?) : Line

    /** A tool call as one line. [result] is its result, shown only when the row is expanded. */
    data class Tool(
        override val key: String,
        val name: String,
        val text: String,
        val result: String?,
        override val sidechain: Boolean,
        override val agent: String?,
        val state: ToolState = if (result == null) ToolState.STOPPED else ToolState.DONE,
    ) : Line

    /** A new title or a compaction marker. */
    data class Note(override val key: String, val text: String) : Line {
        override val sidechain: Boolean get() = false
        override val agent: String? get() = null
    }
}

object Transcript {
    /**
     * Maps records to rows. A `result` record attaches to the newest earlier tool row of the same
     * agent that has none yet, and is dropped when there is none.
     *
     * A tool row without a result is [ToolState.RUNNING] while the session is [busy] and its
     * agent has said or been told nothing since, else [ToolState.STOPPED].
     */
    fun lines(records: List<Rec>, busy: Boolean = false): List<Line> {
        val out = ArrayList<Line>(records.size)
        val seen = HashMap<String, Int>()
        for (rec in records) {
            val base = "${rec.t}:${rec.k.name}:${rec.x.hashCode()}"
            val n = seen.merge(base, 1, Int::plus)!!
            val key = "$base:$n"
            when (rec.k) {
                RecKind.USER -> out += Line.Prompt(key, rec.x, rec.op, rec.sc, rec.a)
                RecKind.ASSISTANT -> out += Line.Said(key, rec.x, rec.sc, rec.a)
                RecKind.TOOL -> out += Line.Tool(key, rec.tool ?: "tool", rec.x, null, rec.sc, rec.a)
                RecKind.RESULT -> attach(out, rec)
                RecKind.TITLE -> out += Line.Note(key, "Title: ${rec.x}")
                RecKind.COMPACT -> out += Line.Note(key, rec.x.ifBlank { "Conversation compacted" })
                RecKind.UNKNOWN -> Unit
            }
        }
        markRunning(out, busy)
        return out
    }

    /** True when a tool result's first line reads as a failure. */
    fun isError(result: String): Boolean {
        val first = result.trimStart().lineSequence().firstOrNull()?.trim().orEmpty()
        if (first.startsWith("Exit code ")) return first.removePrefix("Exit code ").trim().takeWhile { it.isDigit() }.let { it.isNotEmpty() && it != "0" }
        return ERROR_STARTS.any { first.startsWith(it, ignoreCase = true) }
    }

    private val ERROR_STARTS = listOf("<tool_use_error>", "Error:", "Error ", "error:", "error[", "fatal:", "Failed", "Traceback", "panicked", "Permission denied", "command not found")

    private fun attach(out: MutableList<Line>, rec: Rec) {
        for (i in out.indices.reversed()) {
            val line = out[i]
            if (line is Line.Tool && line.result == null && line.sidechain == rec.sc && line.agent == rec.a) {
                out[i] = line.copy(result = rec.x, state = if (isError(rec.x)) ToolState.FAILED else ToolState.DONE)
                return
            }
        }
    }

    private fun markRunning(out: MutableList<Line>, busy: Boolean) {
        if (!busy) return
        // Walk back: a thread (main or one subagent) is open until something other than a
        // tool row of it shows up.
        val closed = HashSet<Pair<Boolean, String?>>()
        for (i in out.indices.reversed()) {
            val line = out[i]
            val thread = line.sidechain to line.agent
            when {
                line is Line.Tool && line.result == null && thread !in closed -> out[i] = line.copy(state = ToolState.RUNNING)
                line is Line.Tool -> Unit
                line is Line.Note -> Unit
                else -> closed += thread
            }
        }
    }
}
