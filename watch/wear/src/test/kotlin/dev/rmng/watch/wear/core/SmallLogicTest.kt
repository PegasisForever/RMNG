package dev.rmng.watch.wear.core

import dev.rmng.watch.wear.data.FleetLive
import dev.rmng.watch.wear.net.LinkStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RateLimiterTest {
    @Test fun onePerInterval() {
        val r = RateLimiter(60_000)
        assertEquals(0L, r.tryAcquire(1_000))
        assertEquals(50_000L, r.tryAcquire(11_000))
        assertEquals(1L, r.tryAcquire(60_999))
        assertEquals(0L, r.tryAcquire(61_000))
        assertEquals(60_000L, r.tryAcquire(61_000))
    }

    @Test fun aClockThatWentBackAllowsAtOnce() {
        val r = RateLimiter(60_000)
        assertEquals(0L, r.tryAcquire(100_000))
        assertEquals(0L, r.tryAcquire(5_000))
    }
}

class RoutePolicyTest {
    private val url = "https://box.tail1234.ts.net"

    @Test fun autoPrefersThePhone() {
        assertEquals(RouteChoice.Phone("n1"), RoutePolicy.choose(TransportMode.AUTO, "n1", url))
        assertEquals(RouteChoice.Direct(url), RoutePolicy.choose(TransportMode.AUTO, null, url))
        assertEquals(RouteChoice.Unavailable(RoutePolicy.NOTHING), RoutePolicy.choose(TransportMode.AUTO, null, null))
    }

    @Test fun phoneAndDirectUseOnlyTheirPath() {
        assertEquals(RouteChoice.Phone("n1"), RoutePolicy.choose(TransportMode.PHONE, "n1", null))
        assertEquals(RouteChoice.Unavailable(RoutePolicy.NO_PHONE), RoutePolicy.choose(TransportMode.PHONE, null, url))
        assertEquals(RouteChoice.Direct(url), RoutePolicy.choose(TransportMode.DIRECT, "n1", url))
        assertEquals(RouteChoice.Unavailable(RoutePolicy.NO_URL), RoutePolicy.choose(TransportMode.DIRECT, "n1", null))
    }

    @Test fun modeParsing() {
        assertEquals(TransportMode.DIRECT, TransportMode.parse("DIRECT"))
        assertEquals(TransportMode.AUTO, TransportMode.parse(null))
        assertEquals(TransportMode.AUTO, TransportMode.parse("bluetooth"))
    }
}

class SpeechTextTest {
    @Test fun dropsMarkdown() {
        val md = """
            ## Done

            The **login** redirect is `fixed`. See [the PR](https://github.com/x/y/pull/1).

            - ran `cargo test`
            - pushed

            > quoted
        """.trimIndent()
        assertEquals("Done\nThe login redirect is fixed. See the PR.\nran cargo test\npushed\nquoted", SpeechText.of(md))
    }

    @Test fun codeBlocksAndUrls() {
        val t = "Run this:\n```sh\nrm -rf build\n```\nthen open https://example.com/a?b=c now"
        assertEquals("Run this:\ncode block.\nthen open link now", SpeechText.of(t))
    }

    @Test fun anUnclosedFenceEndsTheText() {
        assertEquals("Start code block.", SpeechText.of("Start ```kotlin\nval x = 1"))
    }

    @Test fun capsLongText() {
        val long = "word ".repeat(2000)
        val out = SpeechText.of(long)
        assertTrue(out.length <= SpeechText.MAX_CHARS + 1)
        assertTrue(out.endsWith("word."))
    }
}

class ZoomPanTest {
    // A 16:9 screenshot in a 456 square view: fitted to 456 x 256.5.
    private val box = ZoomPan.Box(912f, 513f, 456f, 456f)

    @Test fun fit() {
        assertEquals(456f, box.fittedWidth, 0.01f)
        assertEquals(256.5f, box.fittedHeight, 0.01f)
    }

    @Test fun noPanAtFitSize() {
        assertEquals(ZoomPan(), ZoomPan().panBy(100f, 100f, box))
    }

    @Test fun doubleTapZoomsAtTheTapPointAndBack() {
        // A tap 100 px right of center: that image point stays under the finger at 2x.
        val z = ZoomPan().toggledAt(100f, 0f, box)
        assertEquals(2f, z.scale, 0f)
        assertEquals(-100f, z.offsetX, 0.01f)
        assertEquals(0f, z.offsetY, 0.01f)
        // A tap far out clamps to the image edge. A second double tap fits again.
        assertEquals(228f, ZoomPan().toggledAt(-1000f, 0f, box).offsetX, 0.01f)
        assertEquals(ZoomPan(), z.toggledAt(0f, 0f, box))
    }

    @Test fun crownStretchesPastTheLimits() {
        assertEquals(3f, ZoomPan.stretched(3f), 0f)
        assertEquals(ZoomPan.MAX_SCALE + 1f, ZoomPan.stretched(ZoomPan.MAX_SCALE + 3f), 0.001f)
        assertEquals(ZoomPan.MIN_SCALE - 0.1f, ZoomPan.stretched(ZoomPan.MIN_SCALE - 0.3f), 0.001f)
    }

    @Test fun zoomClampsScale() {
        assertEquals(ZoomPan.MAX_SCALE, ZoomPan().zoomBy(100f, box).scale, 0f)
        assertEquals(ZoomPan.MIN_SCALE, ZoomPan().zoomBy(0.1f, box).scale, 0f)
    }

    @Test fun panIsBoundedByTheImageEdges() {
        val z = ZoomPan().zoomBy(2f, box)
        // 912 wide in a 456 view: 228 each way. 513 high: (513 - 456) / 2 = 28.5.
        val p = z.panBy(1000f, -1000f, box)
        assertEquals(228f, p.offsetX, 0.01f)
        assertEquals(-28.5f, p.offsetY, 0.01f)
    }

    @Test fun zoomingOutPullsTheOffsetBackInside() {
        val p = ZoomPan().zoomBy(4f, box).panBy(500f, 0f, box)
        val out = p.zoomBy(0.5f, box)
        assertEquals(2f, out.scale, 0.001f)
        assertTrue(out.offsetX <= 228f)
        assertEquals(0f, out.zoomBy(0.5f, box).offsetX, 0.001f)
    }

    @Test fun crownFactor() {
        assertEquals(1.25f, ZoomPan.crownFactor(100f), 0.001f)
        assertEquals(0.75f, ZoomPan.crownFactor(-100f), 0.001f)
        assertEquals(2f, ZoomPan.crownFactor(10_000f), 0f)
        assertEquals(0.5f, ZoomPan.crownFactor(-10_000f), 0f)
    }
}

class StatusTextTest {
    private val now = 1_000_000_000L

    @Test fun lines() {
        assertEquals("Live via Pixel 10", StatusText.linkLine(FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), now - 1000, now))
        assertEquals(
            "Connecting Wi-Fi 192.168.1.20:9000",
            StatusText.linkLine(FleetLive(Link.CONNECTING), LinkStatus.Direct("http://192.168.1.20:9000", wifi = true), null, now),
        )
        assertEquals(
            "HTTP 502 box.ts.net (updated 3m ago)",
            StatusText.linkLine(FleetLive(Link.RETRYING, "HTTP 502"), LinkStatus.Direct("https://box.ts.net", wifi = false), now - 180_000, now),
        )
        assertEquals(
            "Offline: Phone not reachable",
            StatusText.linkLine(FleetLive(Link.RETRYING, "x"), LinkStatus.Offline(RoutePolicy.NO_PHONE), null, now),
        )
        assertEquals("Live", StatusText.linkLine(FleetLive(Link.LIVE), LinkStatus.Unknown, null, now))
    }

    @Test fun health() {
        val phone = LinkStatus.Phone("Pixel 10")
        assertEquals(FleetHealth.LOADING, StatusText.health(false, FleetLive(Link.CONNECTING), phone))
        assertEquals(FleetHealth.LIVE, StatusText.health(true, FleetLive(Link.CONNECTING), phone))
        assertEquals(FleetHealth.LIVE, StatusText.health(false, FleetLive(Link.LIVE), phone))
        assertEquals(FleetHealth.UNREACHABLE, StatusText.health(true, FleetLive(Link.RETRYING, "HTTP 502"), phone))
        assertEquals(FleetHealth.UNREACHABLE, StatusText.health(false, FleetLive(Link.CONNECTING), LinkStatus.Offline(RoutePolicy.NOTHING)))
    }

    @Test fun triedPath() {
        assertEquals("Tried the phone relay (Pixel 10)", StatusText.triedPath(LinkStatus.Phone("Pixel 10")))
        assertEquals("Tried Wi-Fi to box.lan:9000", StatusText.triedPath(LinkStatus.Direct("http://box.lan:9000/", wifi = true)))
        assertEquals("Tried box.ts.net", StatusText.triedPath(LinkStatus.Direct("https://box.ts.net", wifi = false)))
        assertEquals(RoutePolicy.NO_PHONE, StatusText.triedPath(LinkStatus.Offline(RoutePolicy.NO_PHONE)))
    }
}
