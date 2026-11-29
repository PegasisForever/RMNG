package dev.rmng.watch.wear.ui.motion

import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameMillis
import dev.rmng.watch.wear.io.Haptics

/** The haptic vocabulary of the app (DESIGN.md, haptics choreography). */
enum class Haptic { CLICK, TICK, DOUBLE_CLICK, CONFIRM, HEAVY }

/**
 * Plays haptics on the frame where the matching visual event starts, not after it. An
 * animation that begins with [onFrame] gets its start time and its haptic from the same frame
 * callback, so the buzz and the first moved pixel land together.
 */
@Stable
class HapticChoreographer(private val haptics: Haptics?) {
    /** Plays [haptic] now. For presses, which already run on an input frame. */
    fun play(haptic: Haptic) {
        val h = haptics ?: return
        when (haptic) {
            Haptic.CLICK -> h.click()
            Haptic.TICK -> h.tick()
            Haptic.DOUBLE_CLICK -> h.doubleClick()
            Haptic.CONFIRM -> h.confirm()
            Haptic.HEAVY -> h.heavy()
        }
    }

    /**
     * Waits for the next frame, plays [haptic] inside it and returns that frame's time in ms.
     * Start the visual event from the returned time.
     */
    suspend fun onFrame(haptic: Haptic): Long = withFrameMillis { t ->
        play(haptic)
        t
    }

    companion object {
        /** No vibrator: previews and screenshot tests. */
        val Silent = HapticChoreographer(null)
    }
}

val LocalHaptics = staticCompositionLocalOf { HapticChoreographer.Silent }

/**
 * Plays [haptic] the moment [interactions] reports a press, so a primary action clicks on the
 * finger going down, as the button starts to sink.
 */
@Composable
fun PressHaptic(interactions: InteractionSource, haptic: Haptic = Haptic.CLICK, enabled: Boolean = true) {
    val choreographer = LocalHaptics.current
    LaunchedEffect(interactions, enabled) {
        if (!enabled) return@LaunchedEffect
        interactions.interactions.collect { if (it is PressInteraction.Press) choreographer.play(haptic) }
    }
}
