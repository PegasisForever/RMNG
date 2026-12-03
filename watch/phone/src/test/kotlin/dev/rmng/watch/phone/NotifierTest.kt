package dev.rmng.watch.phone

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.core.app.NotificationCompat
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AttentionBrief
import dev.rmng.watch.shared.AttentionEvent
import dev.rmng.watch.shared.CloneLink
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
    fun theFirstReplyChoiceShowsOnDeskThenMarkSeen() {
        notifier.postAttention(AttentionEvent("pega-we-150", "Add retry to the invoice webhook", lastSaid = "Shall I open the PR?"), null, Agent.CLAUDE)
        val reply = NotificationCompat.getAction(posted("pega-we-150"), 0)!!
        val input = reply.remoteInputs!!.single()
        assertEquals(Notifier.KEY_REPLY, input.resultKey)
        assertEquals(listOf("Show on desk", "Mark seen", "continue", "yes", "stop"), input.choices!!.map { it.toString() })
        assertTrue("your own words too", input.allowFreeFormInput)
        assertEquals(ActionReceiver.ACTION_REPLY, shadowOf(reply.actionIntent).savedIntent.action)
    }

    @Test
    fun theWatchGetsOpenOnWatchAndAnInlineReply() {
        notifier.postAttention(AttentionEvent("pega-we-150", "Add retry to the invoice webhook", lastSaid = "Shall I open the PR?"), null, Agent.CLAUDE)
        val n = posted("pega-we-150")
        val watch = NotificationCompat.WearableExtender(n)
        assertEquals("clone-pega-we-150", watch.dismissalId)
        assertEquals(listOf("Reply", "Open on watch", "Mark seen", "Mute"), watch.actions.map { it.title.toString() })
        // The phone keeps its three.
        assertEquals(listOf("Reply", "Mark seen", "Mute"), n.actions.map { it.title.toString() })

        val reply = watch.actions[0]
        assertTrue(NotificationCompat.Action.WearableExtender(reply).hintDisplayActionInline)
        assertEquals(listOf("Show on desk", "Mark seen", "continue", "yes", "stop"), reply.remoteInputs!!.single().choices!!.map { it.toString() })

        // None opens anything on the phone, so the watch shows no "open on phone" step.
        assertEquals(listOf(false, false, false, false), watch.actions.map { it.showsUserInterface })
        assertEquals(listOf(false, false, false), n.actions.indices.map { NotificationCompat.getAction(n, it)!!.showsUserInterface })

        val open = watch.actions[1]
        assertEquals(R.drawable.ic_watch, open.iconCompat?.resId)
        val pending = shadowOf(open.actionIntent)
        assertTrue(pending.isBroadcast)
        assertEquals(ActionReceiver.ACTION_OPEN_ON_WATCH, pending.savedIntent.action)
        assertEquals("pega-we-150", pending.savedIntent.getStringExtra(Notifier.EXTRA_CLONE))

        // Each watch action runs the same receiver action as the phone's.
        assertEquals(
            listOf(ActionReceiver.ACTION_REPLY, ActionReceiver.ACTION_OPEN_ON_WATCH, ActionReceiver.ACTION_SEEN, ActionReceiver.ACTION_MUTE),
            watch.actions.map { shadowOf(it.actionIntent).savedIntent.action },
        )
    }

    /** A brief replaces the message it summarizes, silently, and leaves the reply after it. */
    @Test
    fun aBriefTakesThePlaceOfTheLongMessage() {
        val event = AttentionEvent("pega-we-150", "Webhook retry", at = 1_795_931_901_541, lastSaid = "Done. " + "Long details. ".repeat(30))
        notifier.postAttention(event, null, Agent.CLAUDE)
        assertEquals("the alert itself sounds", Notification.GROUP_ALERT_ALL, posted("pega-we-150").groupAlertBehavior)
        notifier.appendLine("pega-we-150", "Push it", fromMe = true, serverUrl = null)

        assertTrue(notifier.applyBrief(AttentionBrief("pega-we-150", event.at, "Tests pass, ready to push."), null))
        val n = posted("pega-we-150")
        val messages = requireNotNull(NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)).messages
        assertEquals(listOf("Tests pass, ready to push.", "Push it"), messages.map { it.text.toString() })
        assertEquals("Claude Code", messages.first().person?.name)
        assertEquals(event.at, messages.first().timestamp)
        assertEquals("the swap makes no sound", Notification.GROUP_ALERT_SUMMARY, n.groupAlertBehavior)
    }

    /** A brief with no matching alert showing is not applied, so the service keeps it for the post. */
    @Test
    fun aBriefWithoutItsAlertIsNotApplied() {
        assertFalse(notifier.applyBrief(AttentionBrief("pega-we-150", 1, "Tests pass."), null))
        notifier.postAttention(AttentionEvent("pega-we-150", at = 5, lastSaid = "x".repeat(300)), null)
        assertFalse("another alert's brief", notifier.applyBrief(AttentionBrief("pega-we-150", 4, "Old."), null))
        assertFalse("an empty brief", notifier.applyBrief(AttentionBrief("pega-we-150", 5, " "), null))
        val text = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(posted("pega-we-150"))!!.messages.single().text
        assertEquals("x".repeat(AttentionText.SHORT_MAX - 1) + "…", text.toString())
    }

    /** A live alert posted after its brief came carries the brief from the start. */
    @Test
    fun aBriefThatCameFirstIsTheFirstMessage() {
        notifier.postAttention(AttentionEvent("pega-we-150", at = 5, lastSaid = "x".repeat(300)), null, brief = "Asks which port to use.")
        val text = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(posted("pega-we-150"))!!.messages.single().text
        assertEquals("Asks which port to use.", text.toString())
    }

    /** A tap opens the alerted clone in the web app, not whichever clone the web app shows. */
    @Test
    fun aTapOpensTheAlertedCloneInTheWebApp() {
        notifier.postAttention(AttentionEvent("pega-we-150", "Done"), "rmng.example:9000/", agent = null, alert = false)
        notifier.postAttention(AttentionEvent("pega-we-131", "Done"), "rmng.example:9000/", agent = null, alert = false)
        val first = shadowOf(posted("pega-we-150").contentIntent)
        assertTrue(first.isActivityIntent)
        assertEquals(Intent.ACTION_VIEW, first.savedIntent.action)
        assertEquals("https://rmng.example:9000/?clone=pega-we-150", first.savedIntent.dataString)
        // Each clone keeps its own link: the second post does not overwrite the first.
        assertEquals("https://rmng.example:9000/?clone=pega-we-131", shadowOf(posted("pega-we-131").contentIntent).savedIntent.dataString)
        assertEquals("https://rmng.example:9000/?clone=pega-we-150", shadowOf(posted("pega-we-150").contentIntent).savedIntent.dataString)

        // With no server URL, a tap opens this app.
        notifier.postAttention(AttentionEvent("pega-we-120", "Done"), null, agent = null, alert = false)
        assertEquals(MainActivity::class.java.name, shadowOf(posted("pega-we-120").contentIntent).savedIntent.component?.className)
    }

    @Test
    fun openOnWatchSendsTheCloneLink() {
        val intent = OpenOnWatch.intent("pega-we-150")
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(setOf(Intent.CATEGORY_BROWSABLE), intent.categories)
        assertEquals("rmng-watch://clone/pega-we-150", intent.dataString)

        // An id is one path segment, whatever it holds.
        val odd = OpenOnWatch.intent("we 1/2?")
        assertEquals("rmng-watch://clone/we%201%2F2%3F", odd.dataString)
        assertEquals("we 1/2?", CloneLink.cloneId(odd.data))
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

    @Test
    fun actionIconsDraw() {
        for ((name, id) in listOf("reply" to R.drawable.ic_reply, "watch" to R.drawable.ic_watch, "done" to R.drawable.ic_done, "mute" to R.drawable.ic_mute)) {
            val drawable = requireNotNull(app.getDrawable(id))
            val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, 96, 96)
            drawable.setTint(Color.WHITE)
            drawable.draw(Canvas(bitmap))
            assertTrue("$name draws", (0 until 96).any { x -> bitmap.getPixel(x, 48) != 0 })
            save("action_$name", bitmap)
        }
    }

    /** Saves [bitmap] next to the screen shots, to look at. */
    private fun save(name: String, bitmap: Bitmap) {
        val dir = File(System.getProperty("roborazzi.output.dir") ?: return, "notifications").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
