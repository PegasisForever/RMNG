package dev.rmng.watch.wear.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.rmng.watch.shared.ServerConfig
import dev.rmng.watch.shared.rmngDataStore
import dev.rmng.watch.wear.core.QuickReplies
import dev.rmng.watch.wear.core.TransportMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** The watch's own settings. */
data class WearPrefs(
    val mode: TransportMode = TransportMode.AUTO,
    /** The server URL for the Direct path, when it differs from the synced one (a LAN address). */
    val directUrl: String? = null,
    /** The last server URL the phone synced over `/rmng/config`. */
    val phoneUrl: String? = null,
    val quickReplies: List<String> = QuickReplies.DEFAULTS,
    val autoRead: Boolean = false,
    val haptics: Boolean = true,
    /** Talk keeps the mic open while Gemini speaks. Off: the mic waits its turn (design 6.3). */
    val talkFullDuplex: Boolean = false,
    /** Talk asked for the notification permission once, so it does not ask again. */
    val talkAskedNotifications: Boolean = false,
)

/** Reads and writes [WearPrefs] in the app's one DataStore, under "wear." keys. */
class WearSettings(context: Context) {
    private val store = context.applicationContext.rmngDataStore

    val prefs: Flow<WearPrefs> = store.data.map { it.toPrefs() }.distinctUntilChanged()

    suspend fun load(): WearPrefs = prefs.first()

    suspend fun setMode(mode: TransportMode) = store.edit { it[MODE] = mode.name }

    suspend fun setDirectUrl(url: String?) = store.edit {
        val clean = ServerConfig.normalizeUrl(url)
        if (clean == null) it.remove(DIRECT_URL) else it[DIRECT_URL] = clean
    }

    suspend fun setPhoneUrl(url: String?) = store.edit {
        val clean = ServerConfig.normalizeUrl(url)
        if (clean == null) it.remove(PHONE_URL) else it[PHONE_URL] = clean
    }

    suspend fun setQuickReplies(list: List<String>) = store.edit { it[QUICK_REPLIES] = QuickReplies.encode(list) }

    suspend fun resetQuickReplies() = store.edit { it.remove(QUICK_REPLIES) }

    suspend fun setAutoRead(on: Boolean) = store.edit { it[AUTO_READ] = on }

    suspend fun setHaptics(on: Boolean) = store.edit { it[HAPTICS] = on }

    suspend fun setTalkFullDuplex(on: Boolean) = store.edit { it[TALK_FULL_DUPLEX] = on }

    suspend fun setTalkAskedNotifications() = store.edit { it[TALK_ASKED_NOTIFICATIONS] = true }

    private fun Preferences.toPrefs() = WearPrefs(
        mode = TransportMode.parse(this[MODE]),
        directUrl = this[DIRECT_URL],
        phoneUrl = this[PHONE_URL],
        quickReplies = QuickReplies.decode(this[QUICK_REPLIES]),
        autoRead = this[AUTO_READ] ?: false,
        haptics = this[HAPTICS] ?: true,
        talkFullDuplex = this[TALK_FULL_DUPLEX] ?: false,
        talkAskedNotifications = this[TALK_ASKED_NOTIFICATIONS] ?: false,
    )

    companion object {
        val MODE = stringPreferencesKey("wear.transport")
        val DIRECT_URL = stringPreferencesKey("wear.directUrl")
        val PHONE_URL = stringPreferencesKey("wear.phoneUrl")
        val QUICK_REPLIES = stringPreferencesKey("wear.quickReplies")
        val AUTO_READ = booleanPreferencesKey("wear.autoRead")
        val HAPTICS = booleanPreferencesKey("wear.haptics")
        val TALK_FULL_DUPLEX = booleanPreferencesKey("wear.talkFullDuplex")
        val TALK_ASKED_NOTIFICATIONS = booleanPreferencesKey("wear.talkAskedNotifications")
    }
}
