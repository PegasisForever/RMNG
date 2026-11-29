package dev.rmng.watch.phone

import android.app.Application
import android.content.Intent
import android.os.Looper
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** A dismissed attention notification stays dismissed until its clone's attention ends. */
@RunWith(RobolectricTestRunner::class)
class DismissalTest {
    private val app: Application = RuntimeEnvironment.getApplication()

    @Test
    fun theDeleteIntentRecordsTheCloneUntilItLeavesAttention() = runBlocking {
        val settings = PhoneSettings(app)
        app.sendBroadcast(
            Intent(app, ActionReceiver::class.java)
                .setAction(ActionReceiver.ACTION_DISMISSED)
                .putExtra(Notifier.EXTRA_CLONE, "pega-we-150"),
        )
        shadowOf(Looper.getMainLooper()).idle()
        // The receiver writes on Dispatchers.IO under goAsync.
        withTimeout(5_000) { while ("pega-we-150" !in settings.loadDismissed()) delay(20) }

        settings.addDismissed("pega-we-131")
        settings.retainDismissed(listOf("pega-we-131", "pega-we-142"))
        assertEquals(setOf("pega-we-131"), settings.loadDismissed())

        // A new attention event for the clone clears it.
        settings.removeDismissed("pega-we-131")
        assertEquals(emptySet<String>(), settings.loadDismissed())
    }
}
