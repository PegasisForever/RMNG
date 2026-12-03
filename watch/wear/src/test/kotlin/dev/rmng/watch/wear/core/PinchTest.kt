package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.SessionCounts
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.shots.ShotData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which element takes the double pinch, screen by screen. */
class PinchTest {
    /** A settled session at its newest row with Speak enabled: the reply loop's start. */
    private fun session(
        shown: Boolean = true,
        loading: Boolean = false,
        covered: Boolean = false,
        waiting: Boolean = false,
        following: Boolean = true,
        canSpeak: Boolean = true,
        canTalk: Boolean = false,
    ) = Pinch.session(shown, loading, covered, waiting, following, canSpeak, canTalk)

    @Test fun aSessionAtItsNewestRowPressesSpeak() {
        assertEquals(SessionPinch.SPEAK, session())
    }

    @Test fun aSessionScrolledUpGoesToItsNewestRowFirst() {
        assertEquals(SessionPinch.TO_END, session(following = false))
        // Going down needs no Speak: a read only or ended session still scrolls.
        assertEquals(SessionPinch.TO_END, session(following = false, canSpeak = false))
    }

    @Test fun aSessionWithSpeakOffAtItsEndTakesNoPinch() {
        assertEquals(SessionPinch.NONE, session(canSpeak = false))
    }

    @Test fun aWaitingSessionNeverAnswersByPinch() {
        // Its keys answer the question or the prompt, and text would answer it too.
        assertEquals(SessionPinch.NONE, session(waiting = true))
        assertEquals(SessionPinch.NONE, session(waiting = true, following = false))
    }

    @Test fun aWaitingSessionsPinchStartsTalkWhichSendsNothing() {
        assertEquals(SessionPinch.TALK, session(waiting = true, canTalk = true))
        // Scrolled away from the question, the pinch still starts the call.
        assertEquals(SessionPinch.TALK, session(waiting = true, following = false, canTalk = true))
        // Not waiting, the pinch stays Speak's.
        assertEquals(SessionPinch.SPEAK, session(canTalk = true))
        // A call already open over the session covers it.
        assertEquals(SessionPinch.NONE, session(waiting = true, canTalk = true, covered = true))
    }

    @Test fun theTalkCardsConfirmTakesThePinchOutsideItsCountdown() {
        assertEquals(TalkPinch.CONFIRM, Pinch.talk(live = true, card = true, countdown = false, confirming = false, modelSpeaking = true))
        assertEquals(TalkPinch.NONE, Pinch.talk(live = true, card = true, countdown = true, confirming = false, modelSpeaking = false))
        assertEquals(TalkPinch.NONE, Pinch.talk(live = true, card = true, countdown = false, confirming = true, modelSpeaking = false))
    }

    @Test fun withoutACardThePinchInterruptsGeminiOnly() {
        assertEquals(TalkPinch.INTERRUPT, Pinch.talk(live = true, card = false, countdown = false, confirming = false, modelSpeaking = true))
        assertEquals(TalkPinch.NONE, Pinch.talk(live = true, card = false, countdown = false, confirming = false, modelSpeaking = false))
        assertEquals(TalkPinch.NONE, Pinch.talk(live = false, card = true, countdown = false, confirming = false, modelSpeaking = true))
    }

    @Test fun aSessionNotShownLoadingOrCoveredTakesNoPinch() {
        assertEquals(SessionPinch.NONE, session(shown = false))
        assertEquals(SessionPinch.NONE, session(loading = true))
        // The voice screen or the reply list takes over.
        assertEquals(SessionPinch.NONE, session(covered = true))
        assertEquals(SessionPinch.NONE, session(covered = true, following = false))
    }

    private fun voice(
        interrupt: Boolean = false,
        answers: Boolean = false,
        leaving: Boolean = false,
        heard: Boolean = true,
        canRetry: Boolean = false,
    ) = Pinch.voice(interrupt, answers, leaving, heard, canRetry)

    @Test fun theVoiceScreenSendsOnlyOnceWordsShow() {
        assertEquals(VoicePinch.SEND, voice())
        assertEquals(VoicePinch.NONE, voice(heard = false))
    }

    @Test fun aMissOffersTryAgain() {
        assertEquals(VoicePinch.RETRY, voice(heard = false, canRetry = true))
    }

    @Test fun interruptAnAnswerOrAClosingScreenNeverTakesThePinch() {
        assertEquals(VoicePinch.NONE, voice(interrupt = true))
        assertEquals(VoicePinch.NONE, voice(interrupt = true, heard = false, canRetry = true))
        assertEquals(VoicePinch.NONE, voice(answers = true))
        assertEquals(VoicePinch.NONE, voice(answers = true, heard = false, canRetry = true))
        assertEquals(VoicePinch.NONE, voice(leaving = true))
    }

    @Test fun theFleetOpensTheCloneItsCountLeadsWith() {
        // we-142 leads the attention list, as the tile and the complication open it.
        assertEquals(CardPinch("we-142", open = true), Pinch.fleet(ShotData.fleet, front = true) { true })
        assertEquals(CardPinch("we-161", open = true), Pinch.fleet(ShotData.fleetAlert, front = true) { true })
    }

    @Test fun theFleetBringsALeadOutOfViewToTheMiddleFirst() {
        assertEquals(CardPinch("we-142", open = false), Pinch.fleet(ShotData.fleet, front = true) { it != "we-142" })
    }

    @Test fun theFleetTakesNoPinchWhenCoveredOrWithNoLead() {
        assertNull(Pinch.fleet(ShotData.fleet, front = false) { true })
        assertNull(Pinch.fleet(null, front = true) { true })
        // Nothing needs the operator: a pinch would have nowhere to go.
        assertNull(Pinch.fleet(ShotData.fleet.copy(attention = emptyList()), front = true) { true })
    }

    @Test fun theCloneScreenOpensSessionsOnlyWhileOneWaits() {
        val clone = ShotData.clones.first { it.id == "we-142" }
        assertTrue(Pinch.clone(clone, front = true, sessionsShows = true))
        assertTrue(Pinch.clone(clone.copy(sessions = SessionCounts(waiting = 2, busy = 1)), front = true, sessionsShows = true))
        assertFalse(Pinch.clone(clone.copy(sessions = SessionCounts(busy = 2, idle = 1)), front = true, sessionsShows = true))
        assertFalse(Pinch.clone(clone.copy(sessions = null), front = true, sessionsShows = true))
        assertFalse(Pinch.clone(null, front = true, sessionsShows = true))
        assertFalse(Pinch.clone(clone, front = false, sessionsShows = true))
        assertFalse(Pinch.clone(clone, front = true, sessionsShows = false))
    }

    private fun s(id: String, status: SessionStatus) = AgentSession(id = id, agent = Agent.CLAUDE, status = status)

    @Test fun theSessionsListOpensItsFirstWaitingSession() {
        val list = listOf(s("a", SessionStatus.BUSY), s("b", SessionStatus.WAITING), s("c", SessionStatus.WAITING), s("d", SessionStatus.IDLE))
        assertEquals(CardPinch("b", open = true), Pinch.sessions(list, front = true) { true })
        // Out of view, the list brings it to the middle first.
        assertEquals(CardPinch("b", open = false), Pinch.sessions(list, front = true) { it != "b" })
        assertNull(Pinch.sessions(list, front = false) { true })
        assertNull(Pinch.sessions(list.filter { it.status != SessionStatus.WAITING }, front = true) { true })
        assertNull(Pinch.sessions(null, front = true) { true })
    }

    @Test fun theFleetLeadIsTheAttentionLead() {
        val summary: WatchSummary = ShotData.fleetAlert
        assertEquals(AttentionLead.of(summary)?.id, Pinch.fleet(summary, front = true) { true }?.id)
    }
}
