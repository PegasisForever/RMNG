package dev.rmng.watch.wear.talk

import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.shared.RmngHttpException
import dev.rmng.watch.shared.VoiceSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** One call at a time, the service with it, and a failed call kept to say why. */
@OptIn(ExperimentalCoroutinesApi::class)
class TalkControllerTest {
    private class Host : TalkHost {
        val log = mutableListOf<String>()
        override fun start(title: String) {
            log += "start $title"
        }
        override fun stop() {
            log += "stop"
        }
    }

    /** A server that cannot mint: each call fails at once, with or without a service account. */
    private class NoKeyApi(var status: Int) : RmngApi by Unused {
        override suspend fun voiceSession(clone: String, sid: String, tools: List<String>): VoiceSession =
            throw RmngHttpException(status, "no Vertex AI service account is set", "/api/voice/session")
    }

    private object Unused : RmngApi {
        override suspend fun summary() = error("unused")
        override fun summaryEvents() = error("unused")
        override suspend fun sessions(clone: String) = error("unused")
        override suspend fun session(clone: String, sid: String, tail: Int, full: Boolean) = error("unused")
        override fun sessionEvents(clone: String, sid: String, tail: Int, full: Boolean) = error("unused")
        override suspend fun sendToSession(clone: String, sid: String, text: String, now: Boolean) = error("unused")
        override suspend fun sendKeys(clone: String, sid: String, keys: List<String>) = error("unused")
        override suspend fun chat(clone: String, tail: Int?) = error("unused")
        override fun chatEvents(clone: String, tail: Int?) = error("unused")
        override suspend fun sendChat(clone: String, text: String) = error("unused")
        override suspend fun abortChat(clone: String) = error("unused")
        override suspend fun seen(clone: String) = error("unused")
        override suspend fun mute(clone: String, muted: Boolean) = error("unused")
        override suspend fun screenshot(clone: String, w: Int, h: Int, monitor: Int) = error("unused")
        override suspend fun activate(clone: String) = error("unused")
    }

    private object NoPlatform : TalkPlatform {
        override suspend fun prepareNetwork() = Unit
        override fun link(scope: CoroutineScope, mint: suspend () -> VoiceSession): LiveLink = error("unused")
        override fun audio(sink: AudioSink, fullDuplex: Boolean): CallAudio = error("unused")
        override fun screenOn() = true
        override fun release() = Unit
    }

    private val a = TalkTarget("c1", "s1", "Fix login")
    private val b = TalkTarget("c1", "s2", "Tile previews")

    @Test fun aFailedCallStaysToSayWhyAndRetryStartsAFreshOne() = runTest {
        val host = Host()
        val api = NoKeyApi(502)
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val talk = TalkController(host) { target, shown, onStopped ->
            TalkCall(target, api, NoPlatform, CoroutineScope(scope.coroutineContext + SupervisorJob()), {}, shown, { 0L }, onStopped = onStopped)
        }
        talk.start(a)
        assertTrue(talk.busy)
        runCurrent()
        val failed = talk.call.value
        assertNotNull(failed)
        assertEquals(TalkPhase.FAILED, failed!!.ui.value.phase)
        assertFalse(talk.busy)
        assertEquals(listOf("start Fix login", "stop"), host.log)

        talk.retry()
        runCurrent()
        assertTrue(talk.call.value !== failed)
        assertEquals(listOf("start Fix login", "stop", "start Fix login", "stop"), host.log)

        // Close on the failure: the screen goes.
        talk.end()
        assertNull(talk.call.value)
    }

    @Test fun aSecondStartForTheRunningCallDoesNothingAndAnotherSessionReplacesIt() = runTest {
        val host = Host()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val talk = TalkController(host) { target, shown, onStopped ->
            TalkCall(target, NoKeyApi(502), NoPlatform, CoroutineScope(scope.coroutineContext + SupervisorJob()), {}, shown, { 0L }, onStopped = onStopped)
        }
        talk.start(a)
        val first = talk.call.value
        talk.start(a)
        assertSame(first, talk.call.value)
        talk.start(b)
        assertEquals(b, talk.call.value?.target)
        runCurrent()
        assertFalse(first!!.active)
    }

    @Test fun anEndedCallLeaves() = runTest {
        val host = Host()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val talk = TalkController(host) { target, shown, onStopped ->
            TalkCall(target, NoKeyApi(502), NoPlatform, CoroutineScope(scope.coroutineContext + SupervisorJob()), {}, shown, { 0L }, onStopped = onStopped)
        }
        talk.start(a)
        talk.end()
        runCurrent()
        assertNull(talk.call.value)
        assertEquals("stop", host.log.last())
    }
}
