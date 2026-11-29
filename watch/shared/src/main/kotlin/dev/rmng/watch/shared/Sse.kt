package dev.rmng.watch.shared

import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * One server-sent event. [event] is "message" for the default (unnamed) event. A comment line
 * (the server's keep-alive) is an event named [COMMENT] whose [data] is the comment text.
 */
data class SseEvent(
    val event: String = MESSAGE,
    val data: String = "",
    val id: String? = null,
) {
    val isComment: Boolean get() = event == COMMENT
    val isDefault: Boolean get() = event == MESSAGE

    companion object {
        const val MESSAGE = "message"
        const val COMMENT = ":"
    }
}

/**
 * Line-level SSE parser after the WHATWG event-stream rules: `event:`, `data:` (several lines
 * join with "\n"), `id:`, `retry:` (read and dropped), `:` comments, and a blank line that ends
 * the event. One deviation: a named event with no data line still dispatches, with empty data,
 * so an `event: gone` frame is never lost.
 */
class SseParser {
    private var event: String? = null
    private val data = StringBuilder()
    private var hasData = false
    private var lastId: String? = null
    private var first = true

    /** Feeds one line without its terminator. Returns an event when this line completes one. */
    fun feed(rawLine: String): SseEvent? {
        var line = rawLine
        if (first) {
            first = false
            if (line.startsWith('﻿')) line = line.substring(1)
        }
        if (line.isEmpty()) return dispatch()
        if (line[0] == ':') {
            return SseEvent(SseEvent.COMMENT, line.substring(1).removePrefix(" "), lastId)
        }
        val colon = line.indexOf(':')
        val field = if (colon < 0) line else line.substring(0, colon)
        val value = if (colon < 0) "" else line.substring(colon + 1).removePrefix(" ")
        when (field) {
            "event" -> event = value
            "data" -> {
                if (hasData) data.append('\n')
                data.append(value)
                hasData = true
            }
            "id" -> if ('\u0000' !in value) lastId = value
            else -> Unit // "retry" and unknown fields
        }
        return null
    }

    /** Drops a half-read event, for a stream that ended mid-event. */
    fun reset() {
        event = null
        data.setLength(0)
        hasData = false
    }

    private fun dispatch(): SseEvent? {
        val name = event
        if (!hasData && name.isNullOrEmpty()) {
            reset()
            return null
        }
        val out = SseEvent(name?.ifEmpty { null } ?: SseEvent.MESSAGE, data.toString(), lastId)
        reset()
        return out
    }
}

/**
 * Parses a flow of SSE lines into events. Comments are dropped unless [comments] is true. A
 * [RelayPaths.ERROR_EVENT] event (written by the phone relay when the server refused the
 * stream) is thrown as [RmngHttpException].
 */
fun Flow<String>.sseEvents(comments: Boolean = false): Flow<SseEvent> = flow {
    val parser = SseParser()
    collect { line ->
        val ev = parser.feed(line) ?: return@collect
        if (ev.isComment && !comments) return@collect
        if (ev.event == RelayPaths.ERROR_EVENT) throw RelayCodec.decodeStreamError(ev.data)
        emit(ev)
    }
}

/**
 * Splits a byte stream into lines on "\n", "\r\n" or "\r", including a "\r\n" split across two
 * chunks. Each line is decoded as UTF-8 once complete, so a multibyte character split across
 * chunks stays whole.
 */
class LineSplitter {
    private val buf = ByteArrayOutputStream()
    private var lastWasCr = false

    fun feed(bytes: ByteArray, off: Int = 0, len: Int = bytes.size - off, onLine: (String) -> Unit) {
        for (i in off until off + len) {
            val b = bytes[i]
            when (b) {
                LF -> {
                    if (lastWasCr) {
                        lastWasCr = false
                    } else {
                        onLine(take())
                    }
                }
                CR -> {
                    onLine(take())
                    lastWasCr = true
                }
                else -> {
                    lastWasCr = false
                    buf.write(b.toInt())
                }
            }
        }
    }

    /** Emits a last line that had no terminator. */
    fun finish(onLine: (String) -> Unit) {
        if (buf.size() > 0) onLine(take())
        lastWasCr = false
    }

    private fun take(): String {
        val s = buf.toString(Charsets.UTF_8.name())
        buf.reset()
        return s
    }

    private companion object {
        const val LF = '\n'.code.toByte()
        const val CR = '\r'.code.toByte()
    }
}

/** Reads [input] to its end, handing each line to [onLine]. Blocks the calling thread. */
inline fun readLines(input: InputStream, onLine: (String) -> Unit) {
    val splitter = LineSplitter()
    val chunk = ByteArray(8192)
    val lines = ArrayList<String>()
    while (true) {
        val n = input.read(chunk)
        if (n < 0) break
        splitter.feed(chunk, 0, n) { lines.add(it) }
        for (l in lines) onLine(l)
        lines.clear()
    }
    splitter.finish { lines.add(it) }
    for (l in lines) onLine(l)
}
