package dev.rmng.watch.wear.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.wear.compose.foundation.AmbientMode
import androidx.wear.compose.foundation.AmbientModeManager
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * An [AmbientModeManager] a test drives, given to the app through LocalAmbientModeManager:
 * [enter] and [exit] ambient mode, and [tick] as the system does about once a minute. Like the
 * library's own, a tick runs the waiting blocks at once and resumes their callers.
 */
class FakeAmbientModeManager : AmbientModeManager {
    override var currentAmbientMode: AmbientMode by mutableStateOf(AmbientMode.Interactive)
        private set

    private val waiting = mutableListOf<() -> Unit>()

    /** How many callers wait for the next tick. */
    val waiters: Int get() = waiting.size

    override suspend fun withAmbientTick(block: () -> Unit) = suspendCancellableCoroutine { c ->
        val callback = { c.resumeWith(runCatching(block)) }
        waiting += callback
        c.invokeOnCancellation { waiting -= callback }
    }

    fun enter(burnIn: Boolean = false) {
        currentAmbientMode = AmbientMode.Ambient(isBurnInProtectionRequired = burnIn, isLowBitAmbientSupported = false)
    }

    fun exit() {
        currentAmbientMode = AmbientMode.Interactive
    }

    fun tick() {
        val now = waiting.toList()
        waiting.clear()
        now.forEach { it() }
    }
}
