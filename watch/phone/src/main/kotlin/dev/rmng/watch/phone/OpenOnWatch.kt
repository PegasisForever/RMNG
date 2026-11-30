package dev.rmng.watch.phone

import android.content.Context
import android.content.Intent
import androidx.concurrent.futures.await
import androidx.wear.remote.interactions.RemoteActivityHelper
import dev.rmng.watch.shared.CloneLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor

/** Starts the RMNG watch app at a clone, from the phone, on every connected watch. */
object OpenOnWatch {
    /** A remote intent must be ACTION_VIEW and BROWSABLE with a data URI. The rest is dropped. */
    fun intent(clone: String): Intent =
        Intent(Intent.ACTION_VIEW, CloneLink.uri(clone)).addCategory(Intent.CATEGORY_BROWSABLE)

    /** Returns once every connected watch took the intent. Throws when none is connected or one reports a failure. */
    suspend fun open(context: Context, clone: String) {
        // The helper's default executor is a new thread per helper.
        RemoteActivityHelper(context, Dispatchers.IO.asExecutor()).startRemoteActivity(intent(clone)).await()
    }
}
