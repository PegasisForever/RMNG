package dev.rmng.watch.wear.tile

import android.content.Context
import android.util.Base64
import androidx.core.content.edit
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The secret the tile's Continue carries to [QuickSendActivity]: 32 random bytes, made once per
 * install. A tile's LaunchAction starts only an exported activity with no permission, so any app
 * on the watch can start that screen. Only the system's tile renderer reads the tile's layout
 * ([FleetTileService] requires `BIND_TILE_PROVIDER`), so a launch without the key did not come
 * from the tile, and the screen sends nothing for it.
 *
 * It sits in its own SharedPreferences file, not the app's DataStore, because the screen checks
 * it in `onCreate`, before any coroutine runs.
 */
object ContinueKey {
    const val EXTRA = "dev.rmng.watch.extra.CONTINUE_KEY"

    /** This install's key, made on first use. */
    @Synchronized
    fun of(context: Context): String {
        val prefs = prefs(context)
        prefs.getString(KEY, null)?.let { return it }
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val key = Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)
        // On disk before the tile carries it.
        prefs.edit(commit = true) { putString(KEY, key) }
        return key
    }

    /** Whether [key], from a launch's extras, is this install's key. Compared in constant time. */
    fun matches(context: Context, key: String?): Boolean {
        val mine = prefs(context).getString(KEY, null) ?: return false
        return key != null && MessageDigest.isEqual(key.toByteArray(), mine.toByteArray())
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private const val FILE = "continue"
    private const val KEY = "key"
}
