package dev.rmng.watch.wear.io

import android.content.Context
import android.os.VibrationEffect
import android.os.VibrationEffect.Composition.PRIMITIVE_CLICK
import android.os.VibrationEffect.Composition.PRIMITIVE_LOW_TICK
import android.os.VibrationEffect.Composition.PRIMITIVE_QUICK_RISE
import android.os.VibrationEffect.Composition.PRIMITIVE_TICK
import android.os.Vibrator
import android.os.VibratorManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowVibrator.PrimitiveEffect

/** What the app's haptics hand the vibrator, for the primitives Robolectric's vibrator reports. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class HapticsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val vibrator: Vibrator get() = context.getSystemService(VibratorManager::class.java).defaultVibrator

    /** Plays [haptic] on a vibrator that supports [primitives], the Haptics setting [on]. */
    private fun play(haptic: Haptic, primitives: List<Int>, on: Boolean = true) {
        shadowOf(vibrator).setSupportedPrimitives(primitives)
        Haptics(context) { on }.play(haptic)
    }

    @Test fun aSupportedCompositionReachesTheVibrator() {
        play(Haptic.RUN_ENDED, listOf(PRIMITIVE_CLICK, PRIMITIVE_TICK, PRIMITIVE_QUICK_RISE))
        assertEquals(
            listOf(PrimitiveEffect(PRIMITIVE_QUICK_RISE, 0.5f, 0), PrimitiveEffect(PRIMITIVE_CLICK, 0.8f, 0)),
            LastVibration.primitives(vibrator),
        )
    }

    @Test fun aMissingPrimitivePlaysThePlainerComposition() {
        play(Haptic.RUN_STARTED, listOf(PRIMITIVE_CLICK, PRIMITIVE_TICK))
        assertEquals(listOf(PrimitiveEffect(PRIMITIVE_TICK, 0.4f, 0)), LastVibration.primitives(vibrator))
    }

    @Test fun noPrimitivesPlayThePredefinedEffect() {
        play(Haptic.NEEDS_YOU, emptyList())
        assertEquals(VibrationEffect.EFFECT_DOUBLE_CLICK, LastVibration.predefined())
        assertEquals(emptyList<PrimitiveEffect>(), LastVibration.primitives(vibrator))
    }

    @Test fun theHapticsSettingOffPlaysNothing() {
        play(Haptic.NEEDS_YOU, listOf(PRIMITIVE_CLICK), on = false)
        assertFalse(shadowOf(vibrator).isVibrating)
    }

    /** The setting is asked once per haptic, at the time it plays. */
    @Test fun theSettingIsAskedOncePerHaptic() {
        var asked = 0
        val haptics = Haptics(context) { asked++; false }
        haptics.play(Haptic.CLICK)
        haptics.play(Haptic.RUN_ENDED)
        assertEquals(2, asked)
    }

    /** On start the app logs what the vibrator supports and what each haptic plays, once. */
    @Test fun theSupportIsLoggedOnce() {
        ShadowLog.clear()
        shadowOf(vibrator).setSupportedPrimitives(listOf(PRIMITIVE_CLICK, PRIMITIVE_TICK, PRIMITIVE_LOW_TICK))
        val haptics = Haptics(context) { true }
        haptics.play(Haptic.CLICK)
        haptics.play(Haptic.TICK)
        val lines = ShadowLog.getLogsForTag("RmngHaptics").map { it.msg }
        assertEquals(lines.toString(), 1, lines.size)
        val line = lines.single()
        assertTrue(line, "CLICK = effect CLICK" in line)
        assertTrue(line, "NEEDS_YOU = CLICK 1.0, +100ms CLICK 1.0" in line)
        assertTrue(line, "RUN_STARTED = LOW_TICK 0.7" in line)
        assertTrue(line, "RUN_ENDED = TICK 0.3, +50ms TICK 0.55, +50ms CLICK 0.9" in line)
    }
}
