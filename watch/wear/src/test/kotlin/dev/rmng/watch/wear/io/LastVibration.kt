package dev.rmng.watch.wear.io

import android.os.Vibrator
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowVibrator
import org.robolectric.shadows.ShadowVibrator.PrimitiveEffect

/**
 * What Robolectric's vibrator got last. On API 36 its shadow keeps the effect as segments, so a
 * composition reads back as primitives and a predefined effect as its segment's effect id.
 */
object LastVibration {
    fun primitives(vibrator: Vibrator): List<PrimitiveEffect> = shadowOf(vibrator).primitiveSegmentsInPrimitiveEffects

    /** The id of the predefined effect played last, or null when the last one was not predefined. */
    fun predefined(): Int? {
        val field = ShadowVibrator::class.java.getDeclaredField("vibrationEffectSegments").apply { isAccessible = true }
        val segment = (field.get(null) as List<*>).singleOrNull() ?: return null
        return runCatching { segment.javaClass.getMethod("getEffectId").invoke(segment) as Int }.getOrNull()
    }
}
