package dev.rmng.watch.phone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.rmng.watch.shared.ServerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Phone restart and app update, while the stream should be held.
 *
 * - `BOOT_COMPLETED`: Android 15 and later refuse to start a `dataSync` foreground service from
 *   a boot receiver of an app that targets 35 or higher. A `connectedDevice` one may start
 *   ([FgsPolicy]), so when a watch is already connected this starts the stream as that.
 *   Otherwise it posts a reminder to open the app, and opening it starts the stream.
 * - `MY_PACKAGE_REPLACED`: an update (`adb install -r`) kills the service. This broadcast still
 *   lets an app start a foreground service, so the stream starts again here.
 */
class SystemReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext
        val pending = goAsync()
        scope.launch {
            try {
                if (!PhoneSettings(app).loadHold() || ServerConfig(app).load() == null) return@launch
                if (action == Intent.ACTION_BOOT_COMPLETED) {
                    // goAsync allows about 10 s. The Wearable API may not be up this early.
                    if (WatchPresence.isConnected(WatchPresence.refresh(app, timeoutMs = 6_000))) {
                        AttentionService.apply(app, watch = true)
                    } else {
                        Notifier(app).apply {
                            ensureChannels()
                            postStopped("The phone restarted. Tap to start the attention stream again.")
                        }
                    }
                } else {
                    AttentionService.apply(app)
                }
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
