package dev.rmng.watch.wear.io

import dev.rmng.watch.wear.io.HapticPlay.Composed
import dev.rmng.watch.wear.io.HapticPlay.Effect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Which play each haptic picks for a vibrator, from a fake set of supported primitives. The
 * watch's own set is unknown until the app asks it: the log line on start reports it.
 */
class HapticDesignTest {
    private val all = Primitive.entries.toSet()
    private val clickAndTick = setOf(Primitive.CLICK, Primitive.TICK)
    private val clickOnly = setOf(Primitive.CLICK)
    private val none = emptySet<Primitive>()

    /** [haptic]'s play on a vibrator that supports [supported], asked as areAllPrimitivesSupported asks. */
    private fun play(haptic: Haptic, supported: Set<Primitive>): HapticPlay = haptic.design.choose { it.all(supported::contains) }

    private fun composed(vararg pulses: Pulse) = Composed(pulses.toList())

    @Test fun everyPrimitiveGivesEachHapticItsRichestComposition() {
        assertEquals(composed(Pulse(Primitive.CLICK, 1f), Pulse(Primitive.CLICK, 1f, 100)), play(Haptic.NEEDS_YOU, all))
        assertEquals(composed(Pulse(Primitive.LOW_TICK, 0.7f)), play(Haptic.RUN_STARTED, all))
        assertEquals(composed(Pulse(Primitive.QUICK_RISE, 0.5f), Pulse(Primitive.CLICK, 0.8f)), play(Haptic.RUN_ENDED, all))
        assertEquals(composed(Pulse(Primitive.TICK, 0.6f), Pulse(Primitive.CLICK, 1f, 70)), play(Haptic.CONFIRM, all))
    }

    /** Without the low tick and the rise, a run start ticks softly and a run end climbs three steps. */
    @Test fun clickAndTickGiveThePlainerCompositions() {
        assertEquals(composed(Pulse(Primitive.CLICK, 1f), Pulse(Primitive.CLICK, 1f, 100)), play(Haptic.NEEDS_YOU, clickAndTick))
        assertEquals(composed(Pulse(Primitive.TICK, 0.4f)), play(Haptic.RUN_STARTED, clickAndTick))
        assertEquals(
            composed(Pulse(Primitive.TICK, 0.3f), Pulse(Primitive.TICK, 0.55f, 50), Pulse(Primitive.CLICK, 0.9f, 50)),
            play(Haptic.RUN_ENDED, clickAndTick),
        )
        assertEquals(composed(Pulse(Primitive.TICK, 0.6f), Pulse(Primitive.CLICK, 1f, 70)), play(Haptic.CONFIRM, clickAndTick))
    }

    /** A composition plays only when every one of its primitives is supported. */
    @Test fun aMissingPrimitiveFallsBackToThePredefinedEffect() {
        assertEquals(composed(Pulse(Primitive.CLICK, 1f), Pulse(Primitive.CLICK, 1f, 100)), play(Haptic.NEEDS_YOU, clickOnly))
        assertEquals(Effect(Predefined.TICK), play(Haptic.RUN_STARTED, clickOnly))
        assertEquals(Effect(Predefined.CLICK), play(Haptic.RUN_ENDED, clickOnly))
        assertEquals(Effect(Predefined.CLICK), play(Haptic.CONFIRM, clickOnly))
    }

    @Test fun noPrimitivesGiveEveryHapticItsPredefinedEffect() {
        val expected = mapOf(
            Haptic.CLICK to Predefined.CLICK,
            Haptic.TICK to Predefined.TICK,
            Haptic.CONFIRM to Predefined.CLICK,
            Haptic.HEAVY to Predefined.HEAVY_CLICK,
            Haptic.NEEDS_YOU to Predefined.DOUBLE_CLICK,
            Haptic.RUN_STARTED to Predefined.TICK,
            Haptic.RUN_ENDED to Predefined.CLICK,
            Haptic.CALL_ENDED to Predefined.TICK,
        )
        assertEquals(expected.keys, Haptic.entries.toSet())
        expected.forEach { (h, e) -> assertEquals(h.name, Effect(e), play(h, none)) }
    }

    /** Presses, ticks and errors stay the platform's tuned effects, whatever the vibrator supports. */
    @Test fun thePlatformEffectsNeverCompose() {
        for (h in listOf(Haptic.CLICK, Haptic.TICK, Haptic.HEAVY)) assertEquals(h.design.fallback.let(::Effect), play(h, all))
    }

    /** Each set of primitives is asked for whole, richest first, and the search stops at a match. */
    @Test fun theVibratorIsAskedForWholeSetsInOrder() {
        val asked = mutableListOf<Set<Primitive>>()
        Haptic.RUN_ENDED.design.choose { asked += it; Primitive.QUICK_RISE !in it }
        assertEquals(listOf(setOf(Primitive.QUICK_RISE, Primitive.CLICK), setOf(Primitive.TICK, Primitive.CLICK)), asked)
    }

    /**
     * The three fleet haptics feel different from each other and from the delivered confirm, on a
     * vibrator with every primitive and on one with only click and tick.
     */
    @Test fun theFleetHapticsStayDistinct() {
        val fleet = listOf(Haptic.NEEDS_YOU, Haptic.RUN_STARTED, Haptic.RUN_ENDED, Haptic.CONFIRM)
        for (set in listOf(all, clickAndTick)) {
            val plays = fleet.map { play(it, set) }
            assertEquals("$set: $plays", plays.size, plays.toSet().size)
        }
        assertNotEquals(play(Haptic.RUN_STARTED, none), play(Haptic.NEEDS_YOU, none))
    }

    /** Every scale is in the platform's 0 to 1 range, and every delay is 0 or more. */
    @Test fun everyPulseIsInRange() {
        for (h in Haptic.entries) for (c in h.design.compositions) for (p in c) {
            assertEquals("$h $p", true, p.scale in 0f..1f && p.delayMs >= 0)
        }
    }
}
