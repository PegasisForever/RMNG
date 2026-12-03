package dev.rmng.watch.wear.talk

import dev.rmng.watch.wear.talk.Affirmation.Verdict.NO
import dev.rmng.watch.wear.talk.Affirmation.Verdict.NONE
import dev.rmng.watch.wear.talk.Affirmation.Verdict.YES
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProposalsTest {
    @Test
    fun naturalAgreementCounts() {
        for (said in listOf(
            "yes", "Yeah.", "yeah do that", "sure, go with two", "Sure", "okay", "OK go ahead", "yep",
            "sounds good", "go for it", "that's right", "Yes please.", "do it", "alright", "absolutely",
            "uh huh", "perfect, send it", "correct", "please do", "that's fine",
        )) {
            assertEquals(said, YES, Affirmation.verdict(said, option = if ("two" in said) 2 else null))
        }
    }

    @Test
    fun negationsHedgesAndQuestionsDoNot() {
        for (said in listOf(
            "no", "no, yes", "yes, wait", "yes but only this time", "approve, but only this time",
            "I guess", "hmm", "hold on", "don't", "not yet", "yeah, actually no", "yes or no",
            "is that the right one?", "maybe", "cancel", "stop", "nope", "yes, hang on",
        )) {
            assertEquals(said, NO, Affirmation.verdict(said))
        }
        for (said in listOf("", "   ", "the database one", "tell me more")) assertEquals(said, NONE, Affirmation.verdict(said))
        // "Please", "right" and "fine" often start a request rather than agree.
        assertEquals(NONE, Affirmation.verdict("please explain option two", option = 2))
        assertEquals(NONE, Affirmation.verdict("right, what does it change"))
        assertEquals(NONE, Affirmation.verdict("fine"))
    }

    @Test
    fun namingAnotherOptionIsNotAgreement() {
        assertEquals(YES, Affirmation.verdict("yes, two", option = 2))
        assertEquals(YES, Affirmation.verdict("yeah the second one", option = 2))
        assertEquals(NO, Affirmation.verdict("yes, three", option = 2))
        assertEquals(NO, Affirmation.verdict("go with 1", option = 2))
        // Numbers in a message mean nothing for agreement.
        assertEquals(YES, Affirmation.verdict("yes send it to all 3", option = null))
    }

    @Test
    fun textTheWatchSentNeverCounts() {
        assertEquals(NONE, Affirmation.verdict("[update] yes the session moved"))
        assertEquals(NONE, Affirmation.verdict("[host agent replied] Yes, it passes."))
        assertEquals(NONE, Affirmation.verdict(" [watch] yes"))
        assertTrue(Affirmation.fromWatch("[WATCH] x"))
    }

    private fun proposal(id: String, now: Long, callId: String = "c1", option: Int? = null) =
        Proposal(id, ProposalKind.ANSWER, callId, "k", now, "effect", "card", option = option)

    @Test
    fun onlyWordsAfterTheReadBackFinishedPlayingCount() = runTest {
        var now = 0L
        val ps = Proposals { now }
        val p = ps.propose { id, t -> proposal(id, t, option = 2) }
        // Said over the read-back, before playback ended: ignored.
        ps.onInputTranscript("yes")
        assertEquals("", ps.heardSinceProposal())
        assertFalse(ps.listening())
        ps.onPlaybackDone()
        ps.onInputTranscript("[update] yes")
        ps.onInputTranscript("sure, go with")
        ps.onInputTranscript("two")
        assertEquals("sure, go with two", ps.heardSinceProposal())
        assertEquals(YES, ps.agreement(p.id))
        // A second playback-done does not restart the window.
        ps.onPlaybackDone()
        assertEquals("sure, go with two", ps.heardSinceProposal())
    }

    @Test
    fun aReadStartsTheWindowOverAndTakeClaimsOnce() {
        val ps = Proposals { 0 }
        val p = ps.propose { id, t -> proposal(id, t) }
        ps.restartWindow()
        assertFalse("nothing to restart before the read-back", ps.listening())
        ps.onPlaybackDone()
        ps.onInputTranscript("okay read me the diff first")
        ps.restartWindow()
        assertFalse(ps.listening())
        assertEquals("", ps.heardSinceProposal())
        ps.onInputTranscript("yes")
        assertEquals("", ps.heardSinceProposal())
        ps.onPlaybackDone()
        assertTrue(ps.listening())

        assertNull(ps.take("p999"))
        assertEquals(p, ps.take(p.id))
        assertNull(ps.take(p.id))
        assertNull(ps.card.value)
    }

    @Test
    fun agreementWaitsBrieflyForALateTranscript() = runTest {
        val ps = Proposals { 0 }
        val p = ps.propose { id, t -> proposal(id, t) }
        ps.onPlaybackDone()
        val verdict = async { ps.agreement(p.id) }
        advanceTimeBy(1_000)
        ps.onInputTranscript("yeah")
        runCurrent()
        assertEquals(YES, verdict.await())

        val q = ps.propose { id, t -> proposal(id, t) }
        ps.onPlaybackDone()
        val none = async { ps.agreement(q.id) }
        advanceTimeBy(1_600)
        assertEquals(NONE, none.await())
    }

    @Test
    fun aNewerProposalReplacesTheOlderOneAndItsYes() = runTest {
        val ps = Proposals { 0 }
        val first = ps.propose { id, t -> proposal(id, t) }
        ps.onPlaybackDone()
        ps.onInputTranscript("yes")
        val second = ps.propose { id, t -> proposal(id, t) }
        assertNull(ps.live(first.id))
        assertEquals(second, ps.card.value)
        // The yes was for the first one.
        assertEquals("", ps.heardSinceProposal())
        assertEquals(NONE, ps.agreement(first.id))
    }

    @Test
    fun cancellationByIdByToolCallAndByAge() {
        var now = 0L
        val ps = Proposals { now }
        val a = ps.propose { id, t -> proposal(id, t, callId = "call-a") }
        assertFalse(ps.cancel("p999"))
        assertTrue(ps.cancel(a.id))
        assertNull(ps.card.value)

        val b = ps.propose { id, t -> proposal(id, t, callId = "call-b") }
        ps.cancelCalls(listOf("call-x"))
        assertEquals(b, ps.live(b.id))
        ps.cancelCalls(listOf("call-b"))
        assertNull(ps.live(b.id))

        val c = ps.propose { id, t -> proposal(id, t) }
        now = Proposals.MAX_AGE_MS + 1
        assertNull(ps.live(c.id))
        assertNull(ps.card.value)
    }
}
