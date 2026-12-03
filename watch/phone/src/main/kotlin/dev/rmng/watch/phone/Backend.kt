package dev.rmng.watch.phone

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import dev.rmng.watch.shared.HttpTransport
import dev.rmng.watch.shared.RelayCodec
import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.shared.RmngApiClient
import dev.rmng.watch.shared.ServerConfig
import dev.rmng.watch.shared.rmngDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** Phone-only settings, kept in the app's one DataStore. */
class PhoneSettings(context: Context) {
    private val store = context.applicationContext.rmngDataStore

    /** "Hold the attention stream". On by default. */
    val hold: Flow<Boolean> = store.data.map { it[HOLD] ?: true }.distinctUntilChanged()

    suspend fun loadHold(): Boolean = hold.first()

    suspend fun setHold(on: Boolean) {
        store.edit { it[HOLD] = on }
    }

    /**
     * Clones whose attention notification the operator dismissed (or handled with Show on desk,
     * Mark seen or Mute) during their current attention. A reconnect does not post these again. A clone
     * leaves the set when it leaves the attention list or raises a new attention event.
     */
    suspend fun loadDismissed(): Set<String> = store.data.map { it[DISMISSED] ?: emptySet() }.first()

    suspend fun addDismissed(clone: String) {
        store.edit { it[DISMISSED] = (it[DISMISSED] ?: emptySet()) + clone }
    }

    suspend fun removeDismissed(clone: String) {
        store.edit { prefs ->
            val now = prefs[DISMISSED] ?: return@edit
            if (clone in now) prefs[DISMISSED] = now - clone
        }
    }

    /** Keeps only the clones still in [attention]. Writes nothing when no entry goes. */
    suspend fun retainDismissed(attention: Collection<String>) {
        store.edit { prefs ->
            val now = prefs[DISMISSED] ?: return@edit
            val kept = now.filterTo(HashSet()) { it in attention }
            if (kept.size != now.size) prefs[DISMISSED] = kept
        }
    }

    companion object {
        val HOLD = booleanPreferencesKey("phone.holdStream")
        val DISMISSED = stringSetPreferencesKey("phone.dismissedAttention")
    }
}

/**
 * The phone's way to the control server. The relay, the attention stream and the notification
 * actions share one [HttpTransport] (and so one OkHttp connection pool) per server URL.
 */
object Backend {
    const val NO_SERVER = "no server URL is set in the RMNG Watch phone app"

    @Volatile
    private var cached: HttpTransport? = null

    @Volatile
    private var relayCached: HttpTransport? = null

    fun transport(url: String): HttpTransport {
        val want = url.trim().trimEnd('/')
        cached?.let { if (it.baseUrl == want) return it }
        return HttpTransport(want).also { cached = it }
    }

    /**
     * [transport] with each request cut off after [RelayCodec.CALL_TIMEOUT_S], for the watch's
     * relayed requests: the phone answers 504 before the watch gives up on the phone, so a slow
     * send reads as "may have been sent", not as a failure to try again.
     */
    fun relayTransport(url: String): HttpTransport {
        val base = transport(url)
        relayCached?.let { if (it.baseUrl == base.baseUrl) return it }
        return base.withCallTimeout(RelayCodec.CALL_TIMEOUT_S).also { relayCached = it }
    }

    /** The API at the saved server URL, or null when none is set. */
    suspend fun api(context: Context): RmngApi? =
        ServerConfig(context).load()?.let { RmngApiClient(transport(it)) }
}
