package dev.rmng.watch.wear.io

import android.content.Context
import android.os.VibrationEffect
import android.os.VibratorManager

/** Predefined vibrations, off when the haptics setting is off. */
class Haptics(context: Context, private val enabled: () -> Boolean) {
    private val vibrator = context.applicationContext.getSystemService(VibratorManager::class.java).defaultVibrator

    /** A message or key press went out, or a primary action was pressed. */
    fun click() = play(VibrationEffect.EFFECT_CLICK)

    /** A light detent: a toggle, a chip, a crown step. */
    fun tick() = play(VibrationEffect.EFFECT_TICK)

    /** A clone wants the operator, while the app is open. */
    fun doubleClick() = play(VibrationEffect.EFFECT_DOUBLE_CLICK)

    /** An action failed. */
    fun heavy() = play(VibrationEffect.EFFECT_HEAVY_CLICK)

    /**
     * A message was delivered: a soft tick, then a firm click 70 ms later. Falls back to a click
     * where the vibrator has no composition primitives.
     */
    fun confirm() {
        if (!enabled() || !vibrator.hasVibrator()) return
        if (vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK, VibrationEffect.Composition.PRIMITIVE_CLICK)) {
            vibrator.vibrate(
                VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.6f)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 1f, CONFIRM_GAP_MS)
                    .compose(),
            )
        } else {
            vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        }
    }

    private fun play(effect: Int) {
        if (enabled() && vibrator.hasVibrator()) vibrator.vibrate(VibrationEffect.createPredefined(effect))
    }

    private companion object {
        const val CONFIRM_GAP_MS = 70
    }
}
