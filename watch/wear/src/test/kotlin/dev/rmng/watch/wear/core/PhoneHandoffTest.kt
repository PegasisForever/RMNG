package dev.rmng.watch.wear.core

import androidx.wear.remote.interactions.RemoteActivityHelper
import dev.rmng.watch.wear.core.PhoneHandoff.Start
import dev.rmng.watch.wear.io.RemotePhoneOpener
import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneHandoffTest {
    @Test fun aReachablePhoneGetsTheClonesPageOfTheServer() {
        val page = Start.Open("https://rmng.example.com/?clone=we-142")
        assertEquals(page, PhoneHandoff.start("https://rmng.example.com", "we-142", PhoneReach.AVAILABLE))
        // A watch that cannot tell tries.
        assertEquals(page, PhoneHandoff.start("https://rmng.example.com", "we-142", PhoneReach.UNKNOWN))
    }

    @Test fun theServerUrlIsTheStoredOneNormalized() {
        assertEquals(Start.Open("https://rmng.example.com/?clone=we-142"), PhoneHandoff.start("rmng.example.com/", "we-142", PhoneReach.AVAILABLE))
    }

    @Test fun noServerUrlSendsNothing() {
        assertEquals(Start.Refuse(Handoff.NoServer), PhoneHandoff.start(null, "we-142", PhoneReach.AVAILABLE))
        // The missing URL is the first thing to fix, so it wins over a missing phone.
        assertEquals(Start.Refuse(Handoff.NoServer), PhoneHandoff.start(" ", "we-142", PhoneReach.AWAY))
    }

    @Test fun aPhoneThatIsAwaySendsNothing() {
        assertEquals(Start.Refuse(Handoff.NoPhone), PhoneHandoff.start("https://rmng.example.com", "we-142", PhoneReach.AWAY))
    }

    @Test fun aFailedLaunchBlamesThePhoneOnlyWhenItWentAway() {
        assertEquals(Handoff.NoPhone, PhoneHandoff.failed(PhoneReach.AWAY))
        assertEquals(Handoff.NotOpened, PhoneHandoff.failed(PhoneReach.AVAILABLE))
        assertEquals(Handoff.NotOpened, PhoneHandoff.failed(PhoneReach.UNKNOWN))
    }

    @Test fun theHelpersStatusMapsToAReach() {
        assertEquals(PhoneReach.AVAILABLE, RemotePhoneOpener.reachOf(RemoteActivityHelper.STATUS_AVAILABLE))
        assertEquals(PhoneReach.AWAY, RemotePhoneOpener.reachOf(RemoteActivityHelper.STATUS_TEMPORARILY_UNAVAILABLE))
        assertEquals(PhoneReach.AWAY, RemotePhoneOpener.reachOf(RemoteActivityHelper.STATUS_UNAVAILABLE))
        assertEquals(PhoneReach.UNKNOWN, RemotePhoneOpener.reachOf(RemoteActivityHelper.STATUS_UNKNOWN))
        assertEquals(PhoneReach.UNKNOWN, RemotePhoneOpener.reachOf(42))
    }
}
