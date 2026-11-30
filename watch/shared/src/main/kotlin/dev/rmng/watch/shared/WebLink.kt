package dev.rmng.watch.shared

import java.net.URLEncoder

/**
 * The RMNG web app's address for one clone: `<server URL>/?clone=<clone id>`. The web app reads
 * the `clone` parameter (`frontend/app/lib/selection.ts`) and puts that clone on the screen, as
 * a tap on it there does. That also switches the clone on every open desk.
 */
object WebLink {
    /** The parameter that names the open clone. */
    const val CLONE = "clone"

    /**
     * The page of [cloneId] on the server at [serverUrl], or null when no server URL is set.
     * [serverUrl] is normalized as [ServerConfig.normalizeUrl] stores it.
     */
    fun clone(serverUrl: String?, cloneId: String): String? {
        val base = ServerConfig.normalizeUrl(serverUrl) ?: return null
        return "$base/?$CLONE=${URLEncoder.encode(cloneId, "UTF-8")}"
    }
}
