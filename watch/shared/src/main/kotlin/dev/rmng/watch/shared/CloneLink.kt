package dev.rmng.watch.shared

import android.net.Uri

/**
 * The URI that opens the RMNG watch app at a clone: `rmng-watch://clone/<clone id>`, with the id
 * as one percent-encoded path segment. The phone's "Open on watch" sends it to the watch as a
 * remote ACTION_VIEW intent, and the watch's MainActivity has an intent filter for it.
 */
object CloneLink {
    /** Also in the watch app's manifest, in MainActivity's VIEW intent filter. */
    const val SCHEME = "rmng-watch"
    const val HOST = "clone"

    fun uri(cloneId: String): Uri = Uri.Builder().scheme(SCHEME).authority(HOST).appendPath(cloneId).build()

    /** The clone id of [uri], or null for any other URI or a blank id. */
    fun cloneId(uri: Uri?): String? {
        if (uri == null || uri.scheme != SCHEME || uri.host != HOST) return null
        return uri.pathSegments.singleOrNull()?.takeIf { it.isNotBlank() }
    }
}
