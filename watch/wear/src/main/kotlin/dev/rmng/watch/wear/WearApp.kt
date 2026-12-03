package dev.rmng.watch.wear

import android.app.Application
import android.content.Context
import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.shared.RmngApiClient
import dev.rmng.watch.shared.ServerConfig
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.wear.core.FleetBeats
import dev.rmng.watch.wear.data.FleetRepository
import dev.rmng.watch.wear.data.SurfaceUpdater
import dev.rmng.watch.wear.data.WearPrefs
import dev.rmng.watch.wear.data.WearSettings
import dev.rmng.watch.wear.face.facePush
import dev.rmng.watch.wear.io.Haptics
import dev.rmng.watch.wear.io.PhoneOpener
import dev.rmng.watch.wear.io.RemotePhoneOpener
import dev.rmng.watch.wear.io.Speaker
import dev.rmng.watch.wear.net.Connection
import dev.rmng.watch.wear.net.SwitchingTransport
import android.os.SystemClock
import dev.rmng.watch.wear.talk.AndroidTalkPlatform
import dev.rmng.watch.wear.talk.ServiceTalkHost
import dev.rmng.watch.wear.talk.TalkCall
import dev.rmng.watch.wear.talk.TalkConfig
import dev.rmng.watch.wear.talk.TalkController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

class WearApp : Application() {
    val graph: AppGraph by lazy { AppGraph(this) }
}

/**
 * The app's long-lived objects. The tile, complication and Data Layer services use only the
 * stores and [surfaces], so a service start does not open the speech engine or the network.
 */
class AppGraph(context: Context) {
    val app: Context = context.applicationContext
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val settings = WearSettings(app)
    val serverConfig = ServerConfig(app)
    val summaryCache = SummaryCache(app)
    val surfaces by lazy { SurfaceUpdater(app) }

    val prefs: StateFlow<WearPrefs> by lazy { settings.prefs.stateIn(scope, SharingStarted.Eagerly, WearPrefs()) }

    val connection by lazy { Connection(app, settings, serverConfig) }
    val api: RmngApi by lazy { RmngApiClient(SwitchingTransport(connection)) }
    val haptics by lazy { Haptics(app) { prefs.value.haptics } }
    val speaker by lazy { Speaker(app) }

    /** The fleet haptics' state. Screens mark the operator's own actions here ([FleetBeats.acted]). */
    val fleetBeats = FleetBeats()
    val fleet by lazy { FleetRepository(api, summaryCache, surfaces, haptics, scope, fleetBeats) }
    val face by lazy { facePush(app) }
    val phone: PhoneOpener by lazy { RemotePhoneOpener(app) }

    /**
     * Talk, the voice call with Gemini about one session. Each call runs on a scope of its own,
     * one coroutine at a time off the main thread, which it cancels when it ends.
     */
    val talk by lazy {
        TalkController(ServiceTalkHost(app)) { target, shown, onStopped ->
            val callScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
            TalkCall(
                target = target,
                api = api,
                platform = AndroidTalkPlatform(app),
                scope = callScope,
                haptics = haptics::play,
                shown = shown,
                clock = SystemClock::elapsedRealtime,
                config = TalkConfig(fullDuplex = prefs.value.talkFullDuplex),
                onStopped = onStopped,
            )
        }
    }
}

val Context.graph: AppGraph get() = (applicationContext as WearApp).graph
