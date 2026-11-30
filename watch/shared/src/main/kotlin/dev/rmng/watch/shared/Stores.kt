package dev.rmng.watch.shared

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * The app's one preferences DataStore (file "rmng"). DataStore allows one instance per file
 * in a process, so every store in either app reads and writes through this property. An app
 * that needs more keys defines them and uses this same store.
 */
val Context.rmngDataStore: DataStore<Preferences> by preferencesDataStore(name = "rmng")

/**
 * The latest [WatchSummary], kept as its JSON. The phone writes it from the attention stream,
 * the watch from the `/rmng/summary` data item or its own fetches, and the tile and the
 * complication read it.
 */
class SummaryCache(context: Context) {
    private val store = context.applicationContext.rmngDataStore

    /** The cached JSON, or null before the first save. */
    val json: Flow<String?> = store.data.map { it[SUMMARY_JSON] }.distinctUntilChanged()

    /** The cached summary, or null before the first save or when the JSON does not parse. */
    val summary: Flow<WatchSummary?> = json.map { parse(it) }

    /** Epoch ms of the last save. */
    val savedAt: Flow<Long?> = store.data.map { it[SAVED_AT] }.distinctUntilChanged()

    suspend fun load(): WatchSummary? = summary.first()

    /** The cached summary and the epoch ms it was saved at, read from one snapshot of the store. */
    suspend fun loadStamped(): Pair<WatchSummary?, Long?> = store.data.first().let { parse(it[SUMMARY_JSON]) to it[SAVED_AT] }

    suspend fun loadJson(): String? = json.first()

    suspend fun save(summary: WatchSummary) =
        saveJson(RmngJson.encodeToString(WatchSummary.serializer(), summary))

    /** Stores [json] as is. Returns false, and stores nothing, when it is the same as the cache. */
    suspend fun saveJson(json: String, at: Long = System.currentTimeMillis()): Boolean {
        var changed = false
        store.edit {
            if (it[SUMMARY_JSON] != json) {
                it[SUMMARY_JSON] = json
                it[SAVED_AT] = at
                changed = true
            }
        }
        return changed
    }

    companion object {
        val SUMMARY_JSON = stringPreferencesKey("summary.json")
        val SAVED_AT = longPreferencesKey("summary.savedAt")

        fun parse(json: String?): WatchSummary? =
            json?.let { runCatching { RmngJson.decodeFromString(WatchSummary.serializer(), it) }.getOrNull() }
    }
}

/** The control server URL, set on the phone and synced to the watch over `/rmng/config`. */
class ServerConfig(context: Context) {
    private val store = context.applicationContext.rmngDataStore

    /** The URL with no trailing slash, or null when unset. */
    val serverUrl: Flow<String?> = store.data.map { it[SERVER_URL] }.distinctUntilChanged()

    suspend fun load(): String? = serverUrl.first()

    /** A blank [url] clears it. */
    suspend fun save(url: String?) {
        val clean = normalizeUrl(url)
        store.edit { if (clean == null) it.remove(SERVER_URL) else it[SERVER_URL] = clean }
    }

    companion object {
        val SERVER_URL = stringPreferencesKey("server.url")

        /** Trims, drops trailing slashes, and adds "https://" when no scheme is given. Null for blank. */
        fun normalizeUrl(url: String?): String? {
            val t = url?.trim()?.trimEnd('/') ?: return null
            if (t.isEmpty()) return null
            return if ("://" in t) t else "https://$t"
        }
    }
}
