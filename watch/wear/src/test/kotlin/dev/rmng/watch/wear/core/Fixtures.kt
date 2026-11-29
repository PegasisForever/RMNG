package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.RmngJson
import dev.rmng.watch.shared.SessionEvent
import dev.rmng.watch.shared.SseParser
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.shared.toSessionEvent

/** Fixtures copied from watch/shared/src/test/resources/fixtures (the server's JSON shapes). */
object Fixtures {
    fun text(name: String): String =
        checkNotNull(Fixtures::class.java.classLoader!!.getResource("fixtures/$name")) { "missing fixture $name" }.readText()

    fun summary(): WatchSummary = RmngJson.decodeFromString(WatchSummary.serializer(), text("watch_summary.json"))

    /** The session event stream fixture, parsed the way the app parses a live stream. */
    fun sessionEvents(): List<SessionEvent> {
        val parser = SseParser()
        return text("session_events.sse").split("\n").mapNotNull { parser.feed(it) }.mapNotNull { it.toSessionEvent() }
    }
}
