package dev.rmng.watch.phone

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AttentionEvent
import dev.rmng.watch.shared.ServerConfig
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * A reply from the attention notification, as the watch or the phone sends it, through
 * [ActionReceiver] to a fake control server.
 */
@RunWith(RobolectricTestRunner::class)
class ReplyActionTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val notifier = Notifier(app)
    private val server = MockWebServer()

    @Before
    fun start() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifier.ensureChannels()
        server.start()
        ServerConfig(app).save(server.url("/").toString())
        notifier.postAttention(AttentionEvent("pega-we-150", "Add retry to the invoice webhook", lastSaid = "Shall I open the PR?"), null, Agent.CLAUDE)
    }

    @After
    fun stop() {
        server.close()
    }

    private fun showing(): Notification? =
        manager.activeNotifications.firstOrNull { it.tag == AttentionText.tag("pega-we-150") }?.notification

    /** Sends [text] as the Reply action's RemoteInput result, as a picked choice does. */
    private fun reply(text: String) {
        val intent = Intent(app, ActionReceiver::class.java)
            .setAction(ActionReceiver.ACTION_REPLY)
            .putExtra(Notifier.EXTRA_CLONE, "pega-we-150")
        val input = RemoteInput.Builder(Notifier.KEY_REPLY).build()
        RemoteInput.addResultsToIntent(arrayOf(input), intent, Bundle().apply { putCharSequence(Notifier.KEY_REPLY, text) })
        app.sendBroadcast(intent)
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** The receiver works on Dispatchers.IO under goAsync. */
    private suspend fun until(what: String, done: suspend () -> Boolean) {
        try {
            withTimeout(10_000) { while (!done()) delay(20) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for $what", e)
        }
    }

    @Test
    fun showOnDeskSelectsTheCloneAndSendsNoText() = runBlocking {
        server.enqueue(MockResponse.Builder().code(200).body("{}").build())
        reply("show on Desk")

        until("the notification to go") { showing() == null }
        until("the dismissal") { "pega-we-150" in PhoneSettings(app).loadDismissed() }
        val activate = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", activate.method)
        assertEquals("/api/activate", activate.target)
        assertEquals("""{"id":"pega-we-150"}""", activate.body!!.utf8())
        // Selecting the clone clears its unread on the server: no seen call, no message, no chat.
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aFailedShowOnDeskSaysSoAndSendsNoText() = runBlocking {
        server.enqueue(MockResponse.Builder().code(502).body("bad gateway").build())
        reply("Show on desk")

        until("the failure line") { lastLine() == "Not shown on desk: HTTP 502, bad gateway" }
        assertEquals("/api/activate", server.takeRequest(1, TimeUnit.SECONDS)!!.target)
        assertEquals(1, server.requestCount)
        assertTrue(conversation().none { it.second == "Show on desk" })
    }

    @Test
    fun markSeenMarksTheCloneSeenAndSendsNoText() = runBlocking {
        server.enqueue(MockResponse.Builder().code(204).build())
        reply("Mark seen")

        until("the notification to go") { showing() == null }
        until("the dismissal") { "pega-we-150" in PhoneSettings(app).loadDismissed() }
        val seen = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", seen.method)
        assertEquals("/api/hosts/pega-we-150/seen", seen.target)
        // No sessions list, no message, no chat.
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aFailedMarkSeenSaysSoAndSendsNoText() = runBlocking {
        server.enqueue(MockResponse.Builder().code(500).body("database is locked").build())
        reply("Mark seen")

        until("the failure line") { lastLine() == "Not marked seen: HTTP 500, database is locked" }
        assertEquals("/api/hosts/pega-we-150/seen", server.takeRequest(1, TimeUnit.SECONDS)!!.target)
        assertEquals(1, server.requestCount)
        // The operator's pick is not echoed as a sent line.
        assertTrue(conversation().none { it.second == "Mark seen" })
    }

    @Test
    fun anotherChoiceStillGoesToTheAgent() = runBlocking {
        // A server without the sessions routes: the reply goes to the host agent chat.
        server.enqueue(MockResponse.Builder().code(404).body("not found").build())
        server.enqueue(MockResponse.Builder().code(204).build())
        server.enqueue(MockResponse.Builder().code(204).build())
        reply("yes")

        until("the sent line") { lastLine() == "Sent to the host agent" }
        val targets = List(3) { server.takeRequest(1, TimeUnit.SECONDS)!!.let { "${it.method} ${it.target}" } }
        assertEquals(
            listOf("GET /api/hosts/pega-we-150/sessions", "POST /api/chat/pega-we-150", "POST /api/hosts/pega-we-150/seen"),
            targets,
        )
        assertEquals(listOf("Claude Code" to "Shall I open the PR?", "You" to "yes", "RMNG" to "Sent to the host agent"), conversation())
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }

    private fun conversation(): List<Pair<String?, String?>> =
        showing()?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it) }
            ?.messages?.map { it.person?.name?.toString() to it.text?.toString() }
            .orEmpty()

    private fun lastLine(): String? = conversation().lastOrNull()?.second
}
