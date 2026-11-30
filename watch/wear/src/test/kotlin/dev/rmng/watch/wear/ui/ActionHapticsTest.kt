package dev.rmng.watch.wear.ui

import android.app.Application
import android.os.Looper
import android.os.VibrationEffect
import android.os.VibrationEffect.Composition.PRIMITIVE_CLICK
import android.os.VibrationEffect.Composition.PRIMITIVE_TICK
import android.os.VibratorManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.io.LastVibration
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowVibrator.PrimitiveEffect

/** A server action from a screen: the haptic it plays when it is done, and when it fails. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class ActionHapticsTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val vibrator get() = app.getSystemService(VibratorManager::class.java).defaultVibrator

    private class Action(app: Application) : ActionViewModel(app.graph) {
        fun run(ok: Boolean) = act("Done") { if (!ok) throw IOException("HTTP 502") }
    }

    private fun run(ok: Boolean): String? {
        shadowOf(vibrator).setSupportedPrimitives(listOf(PRIMITIVE_CLICK, PRIMITIVE_TICK))
        val action = Action(app)
        action.run(ok)
        shadowOf(Looper.getMainLooper()).idle()
        return action.notice.value
    }

    /** Done plays the delivered haptic, as a sent message does: a tick, then a click. */
    @Test fun aDoneActionPlaysTheConfirm() {
        assertEquals("Done", run(ok = true))
        assertEquals(listOf(PrimitiveEffect(PRIMITIVE_TICK, 0.6f, 0), PrimitiveEffect(PRIMITIVE_CLICK, 1f, 70)), LastVibration.primitives(vibrator))
    }

    @Test fun aFailedActionPlaysTheHeavyClick() {
        assertEquals("Failed: HTTP 502", run(ok = false))
        assertEquals(VibrationEffect.EFFECT_HEAVY_CLICK, LastVibration.predefined())
    }
}
