package dev.rmng.watch.wear.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the start-up re-read of the phone's data items applies. */
class StartPullTest {
    @Test fun aUrlTheWatchAlreadyTookFromThePhoneIsNotAppliedAgain() {
        // The watch took this URL from the phone before. A URL typed on the watch since stays.
        assertFalse(StartPull.wantsUrl("box.tail1234.ts.net/", "https://box.tail1234.ts.net"))
        // A first start, or a phone URL the listener missed.
        assertTrue(StartPull.wantsUrl("https://box.tail1234.ts.net", null))
        assertTrue(StartPull.wantsUrl("https://new.tail1234.ts.net", "https://box.tail1234.ts.net"))
    }

    @Test fun aStoredSummaryIsNotReplacedByThePhonesCopy() {
        assertFalse(StartPull.wantsSummary("""{"v":1}"""))
        assertTrue(StartPull.wantsSummary(null))
    }
}
