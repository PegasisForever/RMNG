package dev.rmng.watch.shared

import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SseParserTest {
    private fun parse(vararg lines: String): List<SseEvent> {
        val p = SseParser()
        return lines.mapNotNull { p.feed(it) }
    }

    @Test
    fun defaultEventIsMessage() {
        val evs = parse("data: {\"v\":1}", "")
        assertEquals(listOf(SseEvent(SseEvent.MESSAGE, "{\"v\":1}")), evs)
        assertTrue(evs[0].isDefault)
    }

    @Test
    fun namedEventAndSpaceRules() {
        val evs = parse("event: ping", "data: {}", "", "event:record", "data:x", "", "data:  two spaces", "")
        assertEquals("ping", evs[0].event)
        assertEquals("{}", evs[0].data)
        assertEquals("record", evs[1].event)
        assertEquals("x", evs[1].data)
        // Only one leading space is dropped.
        assertEquals(" two spaces", evs[2].data)
        // The event name does not carry over to the next event.
        assertEquals(SseEvent.MESSAGE, evs[2].event)
    }

    @Test
    fun multiLineDataJoinsWithNewline() {
        val evs = parse("data: a", "data: b", "data", "")
        assertEquals("a\nb\n", evs.single().data)
    }

    @Test
    fun commentsComeOutAsCommentEvents() {
        val evs = parse(":", ": keep-alive", "data: x", "")
        assertEquals(3, evs.size)
        assertTrue(evs[0].isComment)
        assertEquals("", evs[0].data)
        assertEquals("keep-alive", evs[1].data)
        assertEquals("x", evs[2].data)
    }

    @Test
    fun blankLinesWithoutDataDispatchNothing() {
        assertEquals(emptyList<SseEvent>(), parse("", "", "retry: 3000", "", "unknown: y", ""))
    }

    @Test
    fun namedEventWithoutDataStillDispatches() {
        val evs = parse("event: gone", "")
        assertEquals(listOf(SseEvent("gone", "")), evs)
    }

    @Test
    fun idPersistsAcrossEvents() {
        val evs = parse("id: 7", "data: a", "", "data: b", "")
        assertEquals("7", evs[0].id)
        assertEquals("7", evs[1].id)
    }

    @Test
    fun bomAtStreamStartIsDropped() {
        val evs = parse("﻿event: ping", "data: {}", "")
        assertEquals("ping", evs.single().event)
    }

    @Test
    fun halfEventAtEndIsNotEmitted() {
        assertEquals(emptyList<SseEvent>(), parse("event: record", "data: {\"k\":\"user\"}"))
    }

    @Test
    fun watchFixtureFlow() = runBlocking {
        val evs = Fixtures.sseLines("watch_events.sse").asFlow().sseEvents().toList()
        assertEquals(listOf(SseEvent.MESSAGE, "ping", "attention", "ping"), evs.map { it.event })
        val withComments = Fixtures.sseLines("watch_events.sse").asFlow().sseEvents(comments = true).toList()
        assertEquals(2, withComments.count { it.isComment })
    }

    @Test
    fun relayErrorEventThrows() = runBlocking {
        val lines = RelayCodec.streamErrorFrame(409, "archived").split("\n")
        try {
            lines.asFlow().sseEvents().toList()
            fail("expected RmngHttpException")
        } catch (e: RmngHttpException) {
            assertEquals(409, e.status)
            assertEquals("archived", e.body)
        }
    }

    @Test
    fun lineSplitterHandlesAllTerminatorsAcrossChunks() {
        val text = "event: ping\r\ndata: {}\r\n\r\ndata: é😀\rdata: z\n\nlast"
        val bytes = text.encodeToByteArray()
        // Feed one byte at a time, which splits "\r\n" and every multibyte character.
        val out = mutableListOf<String>()
        val s = LineSplitter()
        for (b in bytes) s.feed(byteArrayOf(b)) { out.add(it) }
        s.finish { out.add(it) }
        assertEquals(listOf("event: ping", "data: {}", "", "data: é😀", "data: z", "", "last"), out)
    }

    @Test
    fun readLinesFromSlowStream() {
        val bytes = Fixtures.text("session_events.sse").encodeToByteArray()
        val trickle = object : InputStream() {
            private val src = ByteArrayInputStream(bytes)
            override fun read(): Int = src.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = src.read(b, off, minOf(len, 7))
        }
        val lines = mutableListOf<String>()
        readLines(trickle) { lines.add(it) }
        assertEquals(Fixtures.sseLines("session_events.sse"), lines)
    }

    @Test
    fun parserIgnoresIdWithNul() {
        val p = SseParser()
        p.feed("id: a\u0000b")
        p.feed("data: x")
        assertNull(p.feed("")!!.id)
    }
}
