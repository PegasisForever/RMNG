package dev.rmng.watch.wear

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.CloneLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The deep link intents, and the phone's "Open on watch" link, as the watch app receives them. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class DeepLinkTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** The intent the watch's companion starts for a remote ACTION_VIEW. */
    private fun view(uri: String) = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addCategory(Intent.CATEGORY_BROWSABLE)

    @Test
    fun theLinkOpensTheClone() {
        assertEquals(DeepLink.Target.Clone("pega-we-150", openWaiting = false), DeepLink.target(view("rmng-watch://clone/pega-we-150")))
    }

    @Test
    fun anEncodedIdComesBackWhole() {
        val uri = CloneLink.uri("we 1/2?")
        assertEquals("rmng-watch://clone/we%201%2F2%3F", uri.toString())
        assertEquals(DeepLink.Target.Clone("we 1/2?", openWaiting = false), DeepLink.target(view(uri.toString())))
    }

    @Test
    fun otherLinksAreAPlainLaunch() {
        for (uri in listOf(
            "rmng-watch://clone/",
            "rmng-watch://clone/a/b",
            "rmng-watch://fleet/pega-we-150",
            "https://clone/pega-we-150",
            "rmng-watch:pega-we-150",
        )) {
            assertNull(uri, DeepLink.target(view(uri)))
        }
    }

    @Test
    fun anExtraIdWinsOverTheLink() {
        val intent = view("rmng-watch://clone/pega-we-150").putExtra(DeepLink.EXTRA_CLONE_ID, "pega-we-142")
        assertEquals(DeepLink.Target.Clone("pega-we-142", openWaiting = false), DeepLink.target(intent))
    }

    /** The face's alias reads as the attention form first, and a clone id wins over the action and the extra form. */
    @Test
    fun theAliasIsReadBeforeAnIdAndAnIdBeforeTheAttentionAction() {
        val alias = Intent().setComponent(ComponentName(context.packageName, DeepLink.ATTENTION_ALIAS))
        assertEquals(DeepLink.Target.Attention, DeepLink.target(alias))
        assertEquals(DeepLink.Target.Attention, DeepLink.target(Intent(alias).putExtra(DeepLink.EXTRA_CLONE_ID, "we-142")))
        val action = DeepLink.openAttention(context).putExtra(DeepLink.EXTRA_CLONE_ID, "we-142")
        assertEquals(DeepLink.Target.Clone("we-142", openWaiting = false), DeepLink.target(action))
        val extra = Intent().putExtra(DeepLink.EXTRA_OPEN_ATTENTION, true).putExtra(DeepLink.EXTRA_CLONE_ID, "we-142")
        assertEquals(DeepLink.Target.Clone("we-142", openWaiting = false), DeepLink.target(extra))
    }

    /** Recents replays the task's first intent: a resume, not the link again. */
    @Test
    fun aLaunchFromRecentsIsAPlainLaunch() {
        val history = Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY
        assertNull(DeepLink.target(DeepLink.openClone(context, "we-142", openWaiting = true).addFlags(history)))
        assertNull(DeepLink.target(DeepLink.openAttention(context).addFlags(history)))
        assertNull(DeepLink.target(view("rmng-watch://clone/we-142").addFlags(history)))
    }

    /** Wear OS's launcher guide: no NEW_TASK or CLEAR_TOP. MainActivity's launch mode does their work. */
    @Test
    fun theIntentsCarryNoTaskFlags() {
        assertEquals(0, DeepLink.openClone(context, "we-142", openWaiting = true).flags)
        assertEquals(0, DeepLink.openAttention(context).flags)
    }

    /** One instance in one task, for the activity and for the watch face's alias of it. */
    @Test
    fun mainActivityIsSingleTask() {
        val pm = context.packageManager
        val main = pm.getActivityInfo(ComponentName(context, MainActivity::class.java), 0)
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TASK, main.launchMode)
        val alias = pm.resolveActivity(Intent().setComponent(ComponentName(context.packageName, DeepLink.ATTENTION_ALIAS)), 0)?.activityInfo
        assertEquals(MainActivity::class.java.name, alias?.targetActivity)
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TASK, alias?.launchMode)
    }

    @Test
    fun theManifestRoutesTheLinkToMainActivity() {
        val resolved = context.packageManager.resolveActivity(view("rmng-watch://clone/pega-we-150"), 0)
        assertEquals(MainActivity::class.java.name, resolved?.activityInfo?.name)
        // The filter is scheme and host only.
        assertNull(context.packageManager.resolveActivity(view("rmng-watch://fleet/x"), 0))
    }
}
