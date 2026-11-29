package dev.rmng.watch.phone

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import androidx.core.app.NotificationCompat
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AttentionEvent
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The attention notification as Android receives it, on Robolectric. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h914dp-night-420dpi")
class NotifierTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val notifier = Notifier(app)

    @Before
    fun allow() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifier.ensureChannels()
    }

    private fun posted(clone: String): Notification =
        requireNotNull(manager.activeNotifications.firstOrNull { it.tag == AttentionText.tag(clone) }).notification

    @Test
    fun theCloneIsTheConversationAndTheAgentTheSender() {
        val event = AttentionEvent("pega-we-150", "Add retry to the invoice webhook", at = 1_795_931_901_541, lastSaid = "Done. Tests pass.\nShall I open the PR?")
        notifier.postAttention(event, "https://box.tail1234.ts.net", Agent.CLAUDE)

        val n = posted("pega-we-150")
        val style = requireNotNull(NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n))
        assertEquals("Add retry to the invoice webhook", style.conversationTitle)
        assertTrue(style.isGroupConversation)
        val message = style.messages.single()
        assertEquals("Done. Tests pass.\nShall I open the PR?", message.text)
        assertEquals("Claude Code", message.person?.name)
        assertNotNull("the sender has the Claude mark as a bitmap avatar", message.person?.icon)
        assertEquals(setOf("pega-we-150"), notifier.showingAttention())

        // A tap leaves it, a swipe reports the dismissal.
        assertFalse(n.flags and Notification.FLAG_AUTO_CANCEL != 0)
        val delete = shadowOf(n.deleteIntent).savedIntent
        assertEquals(ActionReceiver.ACTION_DISMISSED, delete.action)
        assertEquals("pega-we-150", delete.getStringExtra(Notifier.EXTRA_CLONE))
        assertEquals(listOf("Reply", "Mark seen", "Mute"), n.actions.map { it.title.toString() })
    }

    @Test
    fun anUnknownAgentSendsAsTheCloneWithTheRmngMark() {
        notifier.postAttention(AttentionEvent("pega-we-131", "", offline = true), null, agent = null, alert = false)
        val n = posted("pega-we-131")
        val message = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)!!.messages.single()
        assertEquals("pega-we-131", message.person?.name)
        assertEquals("The clone went offline.", message.text)
        assertNotNull(message.person?.icon)
    }

    @Test
    fun aReplyLineKeepsTheConversation() {
        notifier.postAttention(AttentionEvent("pega-we-142", "Fix login redirect", lastSaid = "Ready to merge?"), null, Agent.CODEX)
        notifier.appendLine("pega-we-142", "yes", fromMe = true, null)
        notifier.appendLine("pega-we-142", "Sent to Codex: Fix login redirect", fromMe = false, null)
        val n = posted("pega-we-142")
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)!!
        assertEquals("Fix login redirect", style.conversationTitle)
        assertEquals(listOf("Codex", "You", "RMNG"), style.messages.map { it.person?.name?.toString() })
    }

    @Test
    fun avatarsForEveryAgent() {
        for (agent in Agent.entries) {
            val bitmap = Avatars.bitmap(app, agent)
            assertEquals(192, bitmap.width)
            save("avatar_${agent.name.lowercase()}", bitmap)
        }
    }

    /** Saves [bitmap] next to the screen shots, to look at. */
    private fun save(name: String, bitmap: Bitmap) {
        val dir = File(System.getProperty("roborazzi.output.dir") ?: return, "notifications").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
