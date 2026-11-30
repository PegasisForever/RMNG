package dev.rmng.watch.wear.ui

import android.view.ViewConfiguration
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowViewConfiguration

/**
 * Lets the crown fling under Robolectric. From API 34 the library reads the rotary fling's
 * speed limits per input device (compose-foundation 1.7.2, RotaryScrollable.kt:1218-1231), and
 * Robolectric knows no rotary device, so the platform answers "never fling". These limits are
 * test values, not a watch's.
 */
@Implements(ViewConfiguration::class)
class RotaryFlingShadow : ShadowViewConfiguration() {
    @Implementation(minSdk = 34)
    protected fun getScaledMinimumFlingVelocity(inputDeviceId: Int, axis: Int, source: Int): Int = MIN_FLING

    @Implementation(minSdk = 34)
    protected fun getScaledMaximumFlingVelocity(inputDeviceId: Int, axis: Int, source: Int): Int = MAX_FLING

    private companion object {
        const val MIN_FLING = 100
        const val MAX_FLING = 8_000
    }
}
