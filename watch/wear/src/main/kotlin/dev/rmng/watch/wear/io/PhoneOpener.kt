package dev.rmng.watch.wear.io

import android.content.Context
import android.content.Intent
import androidx.concurrent.futures.await
import androidx.core.net.toUri
import androidx.wear.remote.interactions.RemoteActivityHelper
import dev.rmng.watch.wear.core.PhoneReach
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/** Opens pages on the paired phone. */
interface PhoneOpener {
    /** Whether the phone can take a launch now, updated as that changes. */
    val reach: Flow<PhoneReach>

    /** Opens [url] in the phone's browser. Returns once the phone took it, and throws when it did not. */
    suspend fun open(url: String)
}

/**
 * [PhoneOpener] through `RemoteActivityHelper`: the Wear SDK on Wear OS 6 and later, else a
 * broadcast to the watch's companion app. The phone gets only the URL, as an ACTION_VIEW and
 * BROWSABLE intent, which the phone hands to whatever app opens the URL, usually its browser.
 */
class RemotePhoneOpener(context: Context) : PhoneOpener {
    private val app = context.applicationContext

    // The helper's default executor is a new thread per helper.
    private val helper by lazy { RemoteActivityHelper(app, Dispatchers.IO.asExecutor()) }

    // The helper is made inside the flow, so a watch whose services refuse it reads UNKNOWN.
    // Every session screen collects this, also on a crown switch: the helper and the listener's
    // register and unregister calls to the system run on Dispatchers.IO, off the main thread.
    override val reach: Flow<PhoneReach>
        get() = flow { emitAll(helper.availabilityStatus) }
            .map(::reachOf)
            .catch { emit(PhoneReach.UNKNOWN) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    override suspend fun open(url: String) {
        helper.startRemoteActivity(intent(url)).await()
    }

    companion object {
        /** A remote intent must be ACTION_VIEW and BROWSABLE with a data URI. The rest is dropped. */
        fun intent(url: String): Intent = Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)

        /** `RemoteActivityHelper.availabilityStatus` as a [PhoneReach]. */
        fun reachOf(status: Int): PhoneReach = when (status) {
            RemoteActivityHelper.STATUS_AVAILABLE -> PhoneReach.AVAILABLE
            RemoteActivityHelper.STATUS_UNAVAILABLE, RemoteActivityHelper.STATUS_TEMPORARILY_UNAVAILABLE -> PhoneReach.AWAY
            else -> PhoneReach.UNKNOWN
        }
    }
}
