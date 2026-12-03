package dev.rmng.watch.wear.io

import android.os.VibrationEffect

/**
 * The haptic vocabulary of the app (DESIGN.md, haptics choreography). Each haptic has a
 * [design]: the composition it wants, plainer ones for a vibrator with fewer primitives, and a
 * predefined effect for a vibrator with none of them.
 */
enum class Haptic(val design: HapticDesign) {
    /** A press of a primary action, a session switch: the platform's click. */
    CLICK(HapticDesign(Predefined.CLICK)),

    /** A light detent: a chip, a countdown second, the microphone opening, a zoom step before API 36. */
    TICK(HapticDesign(Predefined.TICK)),

    /** A send or an action was delivered: a soft tick, then a firm click 70 ms later. */
    CONFIRM(HapticDesign(Predefined.CLICK, listOf(Pulse(Primitive.TICK, 0.6f), Pulse(Primitive.CLICK, 1f, 70)))),

    /** A send or an action failed, or may not have gone out. */
    HEAVY(HapticDesign(Predefined.HEAVY_CLICK)),

    /** A clone starts to need the operator: two full-strength clicks 100 ms apart. */
    NEEDS_YOU(HapticDesign(Predefined.DOUBLE_CLICK, listOf(Pulse(Primitive.CLICK, 1f), Pulse(Primitive.CLICK, 1f, 100)))),

    /** A clone starts working: one soft low tick, easy to ignore. */
    RUN_STARTED(
        HapticDesign(
            Predefined.TICK,
            listOf(Pulse(Primitive.LOW_TICK, 0.7f)),
            listOf(Pulse(Primitive.TICK, 0.4f)),
        ),
    ),

    /**
     * A clone stops working and does not ask for the operator: a swell that lands on a click,
     * or three rising steps where the vibrator cannot swell.
     */
    RUN_ENDED(
        HapticDesign(
            Predefined.CLICK,
            listOf(Pulse(Primitive.QUICK_RISE, 0.5f), Pulse(Primitive.CLICK, 0.8f)),
            listOf(Pulse(Primitive.TICK, 0.3f), Pulse(Primitive.TICK, 0.55f, 50), Pulse(Primitive.CLICK, 0.9f, 50)),
        ),
    ),

    /** A Talk call ended: one low tick, the same feel as a run start. */
    CALL_ENDED(
        HapticDesign(
            Predefined.TICK,
            listOf(Pulse(Primitive.LOW_TICK, 0.7f)),
            listOf(Pulse(Primitive.TICK, 0.4f)),
        ),
    ),
}

/** A composition primitive (VibrationEffect.Composition). [id] is the platform's constant. */
enum class Primitive(val id: Int) {
    CLICK(VibrationEffect.Composition.PRIMITIVE_CLICK),
    THUD(VibrationEffect.Composition.PRIMITIVE_THUD),
    SPIN(VibrationEffect.Composition.PRIMITIVE_SPIN),
    QUICK_RISE(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE),
    SLOW_RISE(VibrationEffect.Composition.PRIMITIVE_SLOW_RISE),
    QUICK_FALL(VibrationEffect.Composition.PRIMITIVE_QUICK_FALL),
    TICK(VibrationEffect.Composition.PRIMITIVE_TICK),
    LOW_TICK(VibrationEffect.Composition.PRIMITIVE_LOW_TICK),
}

/** A predefined effect (VibrationEffect.createPredefined). [id] is the platform's constant. */
enum class Predefined(val id: Int) {
    CLICK(VibrationEffect.EFFECT_CLICK),
    TICK(VibrationEffect.EFFECT_TICK),
    DOUBLE_CLICK(VibrationEffect.EFFECT_DOUBLE_CLICK),
    HEAVY_CLICK(VibrationEffect.EFFECT_HEAVY_CLICK),
}

/** One primitive of a composition at [scale], 0 to 1, after [delayMs] of quiet. */
data class Pulse(val primitive: Primitive, val scale: Float, val delayMs: Int = 0) {
    override fun toString(): String = (if (delayMs > 0) "+${delayMs}ms " else "") + "$primitive $scale"
}

/** What the vibrator plays for one haptic. */
sealed interface HapticPlay {
    data class Composed(val pulses: List<Pulse>) : HapticPlay {
        override fun toString(): String = pulses.joinToString(", ")
    }

    data class Effect(val effect: Predefined) : HapticPlay {
        override fun toString(): String = "effect $effect"
    }
}

/**
 * How one haptic feels: [compositions] from the richest to the plainest, then [fallback]. The
 * vibrator plays the first composition whose primitives it supports, all of them.
 */
class HapticDesign(val fallback: Predefined, vararg val compositions: List<Pulse>) {
    /**
     * The play for a vibrator where [supportsAll] says whether it supports every primitive of a
     * set: Vibrator.areAllPrimitivesSupported on the watch, a fake set in tests.
     */
    fun choose(supportsAll: (Set<Primitive>) -> Boolean): HapticPlay =
        compositions.firstOrNull { c -> supportsAll(c.mapTo(LinkedHashSet()) { it.primitive }) }
            ?.let { HapticPlay.Composed(it) }
            ?: HapticPlay.Effect(fallback)
}
