package dev.rmng.watch.wear.talk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioEngineTest {
    // ---- the gate ----

    @Test fun halfDuplexClosesWhileTheModelTalksAndOpensAfterTheTail() {
        val g = DuplexGate(fullDuplex = false, tailMs = 250)
        assertTrue(g.open(0))
        g.modelStarted()
        assertFalse(g.open(100))
        assertTrue(g.heldByModel())
        g.modelDone(1_000)
        assertFalse("the tail keeps it shut", g.open(1_249))
        assertTrue(g.open(1_250))
    }

    @Test fun aTapOpensTheGateAtOnce() {
        val g = DuplexGate(fullDuplex = false, tailMs = 250)
        g.modelStarted()
        g.interrupted()
        assertTrue(g.open(0))
    }

    @Test fun fullDuplexStaysOpenWhileTheModelTalks() {
        val g = DuplexGate(fullDuplex = true)
        g.modelStarted()
        assertTrue(g.open(0))
        assertFalse(g.heldByModel())
    }

    @Test fun aPauseClosesTheGateInBothModes() {
        for (full in listOf(false, true)) {
            val g = DuplexGate(fullDuplex = full)
            g.pause(true)
            assertFalse(g.open(10_000))
            g.pause(false)
            assertTrue(g.open(10_000))
        }
    }

    // ---- the engine, stepped by hand ----

    private class FakeMic : MicInput {
        var level = 1_000
        var error = false
        var started = false
        var released = false
        override fun start() {
            started = true
        }
        override fun read(buf: ByteArray, size: Int): Int {
            if (error) return -3
            for (i in 0 until size step 2) {
                buf[i] = (level and 0xff).toByte()
                buf[i + 1] = (level shr 8).toByte()
            }
            return size
        }
        override fun stop() = Unit
        override fun release() {
            released = true
        }
    }

    private class FakeOut : VoiceOutput {
        val events = mutableListOf<String>()
        var written = 0L
        var played = 0L
        var released = false
        /** Runs once inside the next write, as another thread's flush would. */
        var duringWrite: (() -> Unit)? = null
        override fun play() {
            events += "play"
        }
        override fun pause() {
            events += "pause"
        }
        override fun flush() {
            events += "flush"
            written = 0
            played = 0
        }
        override fun write(pcm: ByteArray, offset: Int, size: Int): Int {
            duringWrite?.let {
                duringWrite = null
                it()
            }
            written += size / 2
            events += "write ${size / 2}"
            return size
        }
        override fun playedFrames(): Long = played
        override fun release() {
            released = true
        }
    }

    private class Sink : AudioSink {
        val frames = mutableListOf<String>()
        val marks = mutableListOf<String>()
        override fun frame(json: String) {
            frames += json
        }
        override fun micClosed() {
            marks += "closed"
        }
        override fun micOpened() {
            marks += "opened"
        }
        override fun drained() {
            marks += "drained"
        }
        override fun failed(reason: String) {
            marks += "failed $reason"
        }
    }

    private class Rig(fullDuplex: Boolean = false) {
        var now = 0L
        val mic = FakeMic()
        val out = FakeOut()
        val sink = Sink()
        val engine = AudioEngine(mic, out, sink, fullDuplex, clock = { now }, prebufferMs = 200, threads = false).apply { start() }
    }

    /** [ms] of 24 kHz audio. */
    private fun pcm(ms: Int) = ByteArray(LiveProtocol.OUTPUT_RATE * 2 * ms / 1000)

    @Test fun eachFrameIs40MsAndGoesOutWhileTheGateIsOpen() {
        val r = Rig()
        assertTrue(r.mic.started)
        assertTrue(r.engine.captureStep())
        assertEquals(1, r.sink.frames.size)
        assertEquals(1_280, AudioEngine.FRAME_BYTES)
        assertTrue(r.sink.frames[0].startsWith("{\"realtimeInput\":{\"audio\":{\"mimeType\":\"audio/pcm;rate=16000\""))
        assertTrue(r.engine.micLevel() > 0f)
    }

    @Test fun theMicWaitsWhileTheModelTalksThenTicksOpenAfterThePlayback() {
        val r = Rig()
        r.engine.play(pcm(100))
        r.engine.captureStep()
        assertEquals(listOf("closed"), r.sink.marks)
        assertEquals("nothing goes out over the model's voice", 0, r.sink.frames.size)

        // Under the prebuffer: nothing plays until the turn ends.
        r.engine.playStep(0)
        assertEquals(listOf("write 2400"), r.out.events)
        r.engine.modelTurnEnded()
        r.engine.playStep(0)
        assertTrue("a short turn plays once it ends", "play" in r.out.events)
        assertTrue(r.engine.modelSpeaking)

        r.out.played = 2_400
        r.now = 1_000
        r.engine.playStep(0)
        assertEquals(listOf("closed", "drained"), r.sink.marks)
        assertFalse(r.engine.modelSpeaking)

        r.now = 1_100
        r.engine.captureStep()
        assertEquals("the tail keeps it shut", 0, r.sink.frames.size)
        r.now = 1_260
        r.engine.captureStep()
        assertEquals(listOf("closed", "drained", "opened"), r.sink.marks)
        assertEquals(1, r.sink.frames.size)
    }

    @Test fun playbackStartsOnceThePrebufferIsQueued() {
        val r = Rig()
        r.engine.play(pcm(120))
        r.engine.play(pcm(120))
        r.engine.playStep(0)
        assertFalse("play" in r.out.events)
        r.engine.playStep(0)
        assertEquals(listOf("write 2880", "play", "write 2880"), r.out.events)
    }

    @Test fun audioPlayingOutWhileTheTurnIsOpenIsNotDrained() {
        val r = Rig()
        r.engine.play(pcm(300))
        r.engine.playStep(0)
        r.out.played = r.out.written
        r.engine.playStep(0)
        assertTrue("an underrun mid turn keeps the mic shut", r.engine.modelSpeaking)
        assertEquals(emptyList<String>(), r.sink.marks.filter { it == "drained" })
    }

    @Test fun aServerInterruptionFlushesAndOpensTheMic() {
        val r = Rig()
        r.engine.play(pcm(300))
        r.engine.captureStep()
        r.engine.flush()
        assertFalse(r.engine.modelSpeaking)
        assertTrue(r.out.events.containsAll(listOf("pause", "flush")))
        r.engine.captureStep()
        assertEquals(listOf("closed", "opened"), r.sink.marks)
        assertEquals(1, r.sink.frames.size)
    }

    @Test fun aTapDropsTheRestOfTheOpenTurn() {
        val r = Rig()
        r.engine.play(pcm(300))
        r.engine.interrupt()
        r.engine.play(pcm(300))
        assertFalse("the rest of the cut off turn is dropped", r.engine.modelSpeaking)
        r.engine.modelTurnEnded()
        r.engine.play(pcm(100))
        assertTrue("the next turn plays", r.engine.modelSpeaking)
    }

    @Test fun aTapAfterTheTurnEndedKeepsTheNextTurn() {
        val r = Rig()
        r.engine.play(pcm(300))
        r.engine.modelTurnEnded()
        r.engine.interrupt()
        r.engine.play(pcm(100))
        assertTrue(r.engine.modelSpeaking)
    }

    @Test fun aPauseSendsNothingAndDropsPlayback() {
        val r = Rig(fullDuplex = true)
        r.engine.play(pcm(300))
        r.engine.pause(true)
        r.engine.captureStep()
        assertEquals(0, r.sink.frames.size)
        assertFalse(r.engine.modelSpeaking)
        r.engine.pause(false)
        r.engine.captureStep()
        assertEquals(1, r.sink.frames.size)
    }

    @Test fun aPausedEngineDropsAudioThatArrives() {
        val r = Rig()
        r.engine.pause(true)
        r.engine.play(pcm(300))
        // Nothing was queued: a playStep would block on the empty queue.
        r.engine.modelTurnEnded()
        r.engine.playStep(0)
        assertFalse(r.engine.modelSpeaking)
        assertFalse(r.out.events.any { it == "play" || it.startsWith("write") })
        r.engine.pause(false)
        r.engine.play(pcm(300))
        assertTrue(r.engine.modelSpeaking)
    }

    @Test fun aFlushDuringAWriteLeavesNothingInTheTrack() {
        val r = Rig()
        r.engine.play(pcm(300))
        r.out.duringWrite = { r.engine.flush() }
        r.engine.playStep(0)
        assertEquals("the chunk written after the flush is dropped", "flush", r.out.events.last())
    }

    @Test fun fullDuplexSendsOverTheModel() {
        val r = Rig(fullDuplex = true)
        r.engine.play(pcm(300))
        r.engine.captureStep()
        assertEquals(1, r.sink.frames.size)
        assertEquals(emptyList<String>(), r.sink.marks)
    }

    @Test fun repeatedReadErrorsFailTheMic() {
        val r = Rig()
        r.mic.error = true
        assertTrue(r.engine.captureStep())
        assertTrue(r.engine.captureStep())
        assertFalse(r.engine.captureStep())
        assertEquals(listOf("failed the microphone stopped (error -3)"), r.sink.marks)
    }

    @Test fun releaseStopsBothSidesAndLetsGoOfTheDevices() {
        val r = Rig()
        r.engine.release()
        assertFalse(r.engine.captureStep())
        assertFalse(r.engine.playStep(0))
        assertTrue(r.mic.released)
        assertTrue(r.out.released)
    }

    @Test fun levelIsTheMeanMagnitudeOfAQuarterOfTheSamples() {
        val loud = ByteArray(80) { i -> if (i % 2 == 0) 0x70.toByte() else 0x17 } // 0x1770 = 6000
        assertEquals(1f, AudioEngine.level(loud, loud.size), 0.001f)
        assertEquals(0f, AudioEngine.level(ByteArray(80), 80), 0f)
        assertEquals(0f, AudioEngine.level(ByteArray(0), 0), 0f)
    }
}
