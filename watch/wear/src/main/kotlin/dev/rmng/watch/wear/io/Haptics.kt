package dev.rmng.watch.wear.io

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

/**
 * Plays the app's haptics ([Haptic]) while the Haptics setting is on. [enabled] is asked once per
 * haptic, before anything else.
 */
class Haptics private constructor(private val enabled: () -> Boolean, private val output: (Haptic) -> Unit) {
    constructor(context: Context, enabled: () -> Boolean) : this(enabled, VibratorOutput(context)::play)

    fun play(haptic: Haptic) {
        if (enabled()) output(haptic)
    }

    companion object {
        /** Haptics that hand each haptic to [output] instead of the vibrator, for tests. */
        internal fun recording(enabled: () -> Boolean, output: (Haptic) -> Unit) = Haptics(enabled, output)
    }
}

/**
 * The watch's vibrator. On creation it asks which primitives the vibrator supports
 * (Vibrator.areAllPrimitivesSupported, for each design's set), builds each haptic's effect once,
 * and logs what it found under [TAG]: `adb logcat -s RmngHaptics`.
 */
private class VibratorOutput(context: Context) {
    private val vibrator: Vibrator = context.applicationContext.getSystemService(VibratorManager::class.java).defaultVibrator
    private val present = vibrator.hasVibrator()
    private val plays: Map<Haptic, HapticPlay> =
        Haptic.entries.associateWith { h -> h.design.choose { set -> vibrator.areAllPrimitivesSupported(*set.map { it.id }.toIntArray()) } }
    private val effects: Map<Haptic, VibrationEffect> = plays.mapValues { (_, play) -> play.effect() }

    init {
        Log.i(TAG, report())
    }

    fun play(haptic: Haptic) {
        if (present) vibrator.vibrate(effects.getValue(haptic))
    }

    /** The vibrator's support and each haptic's play, on one line. */
    private fun report(): String = try {
        val primitives = Primitive.entries.map { p ->
            if (vibrator.areAllPrimitivesSupported(p.id)) "$p ${vibrator.getPrimitiveDurations(p.id).single()}ms" else "$p no"
        }
        val support = vibrator.areEffectsSupported(*Predefined.entries.map { it.id }.toIntArray())
        val predefined = Predefined.entries.mapIndexed { i, e ->
            val s = when (support[i]) {
                Vibrator.VIBRATION_EFFECT_SUPPORT_YES -> "yes"
                Vibrator.VIBRATION_EFFECT_SUPPORT_NO -> "no"
                else -> "unknown"
            }
            "$e $s"
        }
        val envelope = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) vibrator.areEnvelopeEffectsSupported().toString() else "n/a"
        "vibrator ${if (present) "present" else "absent"}, amplitude control ${vibrator.hasAmplitudeControl()}, envelope effects $envelope" +
            " | primitives: ${primitives.joinToString()}" +
            " | predefined: ${predefined.joinToString()}" +
            " | plays: ${plays.entries.joinToString { (h, p) -> "$h = $p" }}"
    } catch (e: RuntimeException) {
        "plays: ${plays.entries.joinToString { (h, p) -> "$h = $p" }} | support query failed: $e"
    }

    private companion object {
        const val TAG = "RmngHaptics"
    }
}

private fun HapticPlay.effect(): VibrationEffect = when (this) {
    is HapticPlay.Effect -> VibrationEffect.createPredefined(effect.id)
    is HapticPlay.Composed -> VibrationEffect.startComposition().apply {
        pulses.forEach { addPrimitive(it.primitive.id, it.scale, it.delayMs) }
    }.compose()
}
