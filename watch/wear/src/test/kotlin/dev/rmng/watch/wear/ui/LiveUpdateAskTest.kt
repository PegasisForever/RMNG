package dev.rmng.watch.wear.ui

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.rmngDataStore
import dev.rmng.watch.wear.core.Handoff
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.io.DataStoreRunStore
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.shots.Watch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The permission question: its reason, and where each answer goes. The DataStore is a singleton
 * for the whole sandbox, so a test that runs the app's own question clears its keys first.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class LiveUpdateAskTest {
    @get:Rule val rule = createComposeRule()

    private val answers = mutableListOf<String>()
    private var visible by mutableStateOf(false)

    private fun show() {
        rule.setContent { Watch { LiveUpdateAskDialog(visible, onAllow = { answers += "allow" }, onNotNow = { answers += "not now" }) } }
    }

    @Test fun itShowsOnlyWhenAsked() {
        show()
        rule.onNodeWithText("Follow the agent?").assertDoesNotExist()
        visible = true
        rule.waitForIdle()
        rule.onNodeWithText("Follow the agent?").assertExists()
        rule.onNodeWithText(LIVE_UPDATE_REASON).assertExists()
    }

    /** The app's own question: it waits for the bubble to land, and Not now is final. */
    @Test fun aRunWithoutThePermissionAsksOnce() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        runBlocking {
            app.rmngDataStore.edit {
                it.remove(DataStoreRunStore.ASKED)
                it.remove(DataStoreRunStore.RUNS)
            }
        }
        val live = app.graph.liveUpdates
        rule.mainClock.autoAdvance = false
        rule.setContent { Watch { LiveUpdateAsk(delayMs = 600) } }
        live.sent("we-142", System.currentTimeMillis())
        idleUntil { live.asking.value }

        rule.mainClock.advanceTimeBy(400)
        rule.onNodeWithText("Follow the agent?").assertDoesNotExist()
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithText("Follow the agent?").assertExists()

        rule.onNodeWithContentDescription("Dismiss").performClick()
        idleUntil { runBlocking { DataStoreRunStore(app).asked() } }
        assertFalse(live.asking.value)
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithText("Follow the agent?").assertDoesNotExist()
    }

    @Test fun theQuestionStepsAsideWhileDimmed() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        runBlocking {
            app.rmngDataStore.edit {
                it.remove(DataStoreRunStore.ASKED)
                it.remove(DataStoreRunStore.RUNS)
            }
        }
        val live = app.graph.liveUpdates
        val ambient = FakeAmbientModeManager()
        rule.mainClock.autoAdvance = false
        rule.setContent { Watch(ambient) { LiveUpdateAsk() } }
        live.sent("we-142", System.currentTimeMillis())
        idleUntil { live.asking.value }
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithText("Follow the agent?").assertExists()

        ambient.enter()
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithText("Follow the agent?").assertDoesNotExist()
        ambient.exit()
        // The recomposition adds the dialog's window through the main looper: let the rule run
        // the clock and the looper together until it shows.
        rule.mainClock.autoAdvance = true
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Follow the agent?").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(live.asking.value)
    }

    /**
     * Allow opens the system prompt. A launch of the singleTask app clears a prompt that sits
     * over it, and the activity then hands back empty results: that answers nothing, so the
     * question shows again and nothing is stored. A denial in the prompt is final.
     */
    @Test fun aPromptClosedWithNoAnswerAsksAgain() {
        val app = clearedApp()
        val live = app.graph.liveUpdates
        val prompt = PromptRegistry()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            Watch { CompositionLocalProvider(LocalActivityResultRegistryOwner provides prompt) { LiveUpdateAsk() } }
        }
        live.sent("we-142", System.currentTimeMillis())
        idleUntil { live.asking.value }
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithContentDescription("Confirm").performClick()
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithText("Follow the agent?").assertDoesNotExist()

        prompt.answer()
        rule.mainClock.autoAdvance = true
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Follow the agent?").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(live.asking.value)
        assertFalse(runBlocking { DataStoreRunStore(app).asked() })

        rule.onNodeWithContentDescription("Confirm").performClick()
        rule.waitForIdle()
        prompt.answer(PackageManager.PERMISSION_DENIED)
        idleUntil { runBlocking { DataStoreRunStore(app).asked() } }
        assertFalse(live.asking.value)
    }

    /**
     * The Continue screen waits for the answer before it closes. The app shows the same question,
     * and an answer given there, while the Continue screen waits in the background, closes it.
     */
    @Test fun anAnswerInTheAppEndsTheWait() {
        val live = clearedApp().graph.liveUpdates
        var closing by mutableStateOf(false)
        var closed = 0
        rule.mainClock.autoAdvance = false
        rule.setContent { Watch { LiveUpdateAsk(shown = closing, onAnswered = { closed++ }) } }
        live.sent("we-142", System.currentTimeMillis())
        idleUntil { live.asking.value }
        closing = true
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithText("Follow the agent?").assertExists()
        assertEquals(0, closed)

        live.answered(granted = false)
        rule.mainClock.advanceTimeBy(100)
        assertEquals(1, closed)
    }

    /**
     * Open on phone's late failure lands while the question shows: the question steps aside, so
     * the two never stack, and comes back once the failure's dialog has gone.
     */
    @Test fun theQuestionWaitsWhileOpenOnPhonesDialogShows() {
        val live = clearedApp().graph.liveUpdates
        var handoff by mutableStateOf<Handoff>(Handoff.None)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            Watch {
                CompositionLocalProvider(LocalOpenDialogs provides remember { OpenDialogs() }) {
                    HandoffDialogs(handoff) { if (handoff == it) handoff = Handoff.None }
                    LiveUpdateAsk()
                }
            }
        }
        live.sent("we-142", System.currentTimeMillis())
        idleUntil { live.asking.value }
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithText("Follow the agent?").assertExists()

        handoff = Handoff.NotOpened
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithText("Not opened").assertExists()
        rule.onNodeWithText("Follow the agent?").assertDoesNotExist()

        handoff = Handoff.None
        rule.mainClock.autoAdvance = true
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Follow the agent?").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(live.asking.value)
    }

    @Test fun allowAndNotNowAnswer() {
        visible = true
        show()
        rule.onNodeWithContentDescription("Confirm").performClick()
        rule.onNodeWithContentDescription("Dismiss").performClick()
        assertEquals(listOf("allow", "not now"), answers)
    }

    /** The app, with the question's keys cleared from the sandbox-wide DataStore. */
    private fun clearedApp(): Application {
        val app = ApplicationProvider.getApplicationContext<Application>()
        runBlocking {
            app.rmngDataStore.edit {
                it.remove(DataStoreRunStore.ASKED)
                it.remove(DataStoreRunStore.RUNS)
            }
        }
        return app
    }

    /**
     * The activity's result registry, as the system prompt drives it: it keeps the launch, and
     * [answer] hands back what ComponentActivity passes on for a permission request. A prompt
     * that closed with no answer gives empty arrays.
     */
    private class PromptRegistry : ActivityResultRegistry(), ActivityResultRegistryOwner {
        private var launched: Int? = null

        override val activityResultRegistry: ActivityResultRegistry get() = this

        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            launched = requestCode
        }

        fun answer(vararg results: Int) {
            val code = checkNotNull(launched) { "no prompt is open" }
            launched = null
            val asked = Array(results.size) { Manifest.permission.POST_NOTIFICATIONS }
            dispatchResult(
                code,
                Activity.RESULT_OK,
                Intent()
                    .putExtra(RequestMultiplePermissions.EXTRA_PERMISSIONS, asked)
                    .putExtra(RequestMultiplePermissions.EXTRA_PERMISSION_GRANT_RESULTS, results),
            )
        }
    }

    /** Runs the main looper until [done], while DataStore works on its own threads. */
    private fun idleUntil(timeoutMs: Long = 10_000, done: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        val looper = shadowOf(Looper.getMainLooper())
        while (true) {
            looper.idle()
            if (done()) return
            check(System.nanoTime() < end) { "timed out" }
            Thread.sleep(5)
        }
    }
}
