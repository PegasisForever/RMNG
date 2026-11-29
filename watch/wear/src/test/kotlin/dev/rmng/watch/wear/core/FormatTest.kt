package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.SessionCounts
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.shared.ToolInFlight
import java.time.OffsetDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FormatTest {
    private val now = 1_795_931_901_541L

    @Test fun ago() {
        assertEquals("now", Format.ago(now, now - 3_000))
        assertEquals("45s", Format.ago(now, now - 45_000))
        assertEquals("3m", Format.ago(now, now - 200_000))
        assertEquals("2h", Format.ago(now, now - 2 * 3_600_000L - 5))
        assertEquals("4d", Format.ago(now, now - 4 * 86_400_000L))
        assertEquals("now", Format.ago(now, now + 60_000))
    }

    @Test fun agoWords() {
        assertEquals("now", Format.agoWords(now, now - 9_000))
        assertEquals("10 s", Format.agoWords(now, now - 10_000))
        assertEquals("59 s", Format.agoWords(now, now - 59_000))
        assertEquals("1 min", Format.agoWords(now, now - 60_000))
        assertEquals("59 min", Format.agoWords(now, now - 3_599_000))
        assertEquals("1 h", Format.agoWords(now, now - 3_600_000))
        assertEquals("1 d", Format.agoWords(now, now - 86_400_000))
        assertEquals("now", Format.agoWords(now, now + 60_000))
    }

    @Test fun duration() {
        assertEquals("12s", Format.duration(12))
        assertEquals("3m", Format.duration(180))
        assertEquals("3m 5s", Format.duration(185))
        assertEquals("1h", Format.duration(3600))
        assertEquals("1h 2m", Format.duration(3720))
    }

    @Test fun resetsInParsesBothServerForms() {
        val base = OffsetDateTime.parse("2026-12-01T12:00:00Z").toInstant().toEpochMilli()
        // The fixture's two forms: fractional seconds with an offset, and Z.
        assertEquals("resets in 4d 3h", Format.resetsIn(base, "2026-12-05T15:00:00.057869+00:00"))
        assertEquals("resets in 1d", Format.resetsIn(base, "2026-12-02T12:21:59Z"))
        assertEquals("resets in 3h 30m", Format.resetsIn(base, "2026-12-01T15:30:00Z"))
        assertEquals("resets in 2h", Format.resetsIn(base, "2026-12-01T14:00:00Z"))
        assertEquals("resets in 12m", Format.resetsIn(base, "2026-12-01T12:12:00Z"))
        assertEquals("resets soon", Format.resetsIn(base, "2026-11-30T12:00:00Z"))
        assertNull(Format.resetsIn(base, null))
        assertNull(Format.resetsIn(base, "next tuesday"))
    }

    @Test fun pct() {
        assertEquals("38%", Format.pct(38.0))
        assertEquals("90%", Format.pct(89.6))
        assertEquals("n/a", Format.pct(null))
    }

    @Test fun sessionCountsLeaveOutZeros() {
        assertEquals("1 waiting, 2 busy", Format.sessionCounts(SessionCounts(busy = 2, waiting = 1, idle = 0)))
        assertEquals("1 idle", Format.sessionCounts(SessionCounts(idle = 1)))
        assertNull(Format.sessionCounts(SessionCounts()))
        assertNull(Format.sessionCounts(null))
    }

    @Test fun cloneSubtitleFromTheFixture() {
        val s = Fixtures.summary()
        fun subtitle(id: String) = Format.cloneSubtitle(s.clone(id)!!, id in s.attention)
        // Host agent busy: its activity wins over the session counts.
        assertEquals("WE-142 · ⚙ bash: rmng desktop c1 screenshot", subtitle("pega-we-142"))
        assertEquals("WE-150 · 1 waiting, 1 idle", subtitle("pega-we-150"))
        assertEquals("WE-142 · 1 busy · muted", subtitle("pega-we-142b"))
        // No ticket, no counts: the state label.
        assertEquals("Needs you", subtitle("pega-we-131"))
        assertEquals("No reading", subtitle("haoran-dev-1642"))
        // An unknown state from a newer server falls back to unknown.
        assertEquals("No reading", subtitle("pega-we-121"))
    }

    @Test fun onlyAttentionClonesNeedYou() {
        // Unread, but left out of the attention list (a muted or sub clone): its state shows.
        val row = Fixtures.summary().clone("pega-we-131")!!
        assertEquals("Needs you", Format.stateLabel(row, attention = true))
        assertEquals("Offline", Format.stateLabel(row, attention = false))
    }

    @Test fun sessionLabels() {
        val s = AgentSession(id = "49a5c1f2", agent = Agent.CODEX, status = SessionStatus.WAITING, waitingFor = "permission prompt")
        assertEquals("Codex", Format.agentLabel(s.agent))
        assertEquals("Waiting: permission prompt", Format.sessionStatus(s))
        assertEquals("Waiting", Format.sessionStatus(s.copy(waitingFor = null)))
        assertEquals("Busy", Format.sessionStatus(s.copy(status = SessionStatus.BUSY)))
    }

    @Test fun toolLine() {
        assertEquals("Bash: cargo test (12s)", Format.toolLine(ToolInFlight("Bash", "cargo test", 12)))
        assertEquals("Read", Format.toolLine(ToolInFlight("Read", " ", null)))
        assertEquals(60 + "Bash: ".length, Format.toolLine(ToolInFlight("Bash", "x".repeat(100), null)).length)
    }

    @Test fun clipAndHost() {
        assertEquals("abc", Format.clip("abc", 5))
        assertEquals("abcd…", Format.clip("abcdefgh", 5))
        assertEquals("box.tail1234.ts.net", Format.host("https://box.tail1234.ts.net/api"))
        assertEquals("192.168.1.20:9000", Format.host("http://192.168.1.20:9000"))
    }
}
