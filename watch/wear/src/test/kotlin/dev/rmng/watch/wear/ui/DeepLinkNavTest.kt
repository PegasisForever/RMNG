package dev.rmng.watch.wear.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.CloneLink
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.shared.rmngDataStore
import dev.rmng.watch.wear.DeepLink
import dev.rmng.watch.wear.MainActivity
import dev.rmng.watch.wear.core.LiveRun
import dev.rmng.watch.wear.core.LiveRuns
import dev.rmng.watch.wear.graph
import dev.rmng.watch.wear.io.LiveUpdateNotifier
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.shots.ShotData
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * MainActivity started with each deep link form, and given new ones while it runs: which screen
 * shows, and where back goes from there. The fleet is [ShotData.fleet]: we-142 and we-155 need
 * you, and we-142 has one waiting session. No server answers, so a sessions list stays empty.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class DeepLinkNavTest {
    @get:Rule val rule = createEmptyComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var controller: ActivityController<MainActivity>? = null
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    @After fun close() {
        controller?.pause()?.stop()?.destroy()
        scenario?.close()
    }

    /** The rmng DataStore is one instance for the whole Robolectric sandbox: every test sets it. */
    private fun store(fleet: WatchSummary?) = runBlocking {
        context.rmngDataStore.edit { it.clear() }
        if (fleet != null) SummaryCache(context).save(fleet)
    }

    private fun main(): MainActivity = controller?.get() ?: run {
        var a: MainActivity? = null
        scenario!!.onActivity { a = it }
        a!!
    }

    /** Starts MainActivity with [intent] over [fleet], and lets the screens settle. */
    private fun launch(intent: Intent, fleet: WatchSummary? = ShotData.fleet, settleMs: Long = 2_000) {
        store(fleet)
        controller = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
        if (fleet != null) awaitFleet()
        step(settleMs)
    }

    /** [ms] of 16 ms frames, running the main looper's tasks between them. */
    private fun step(ms: Long) {
        repeat((ms / 16).toInt()) {
            shadowOf(Looper.getMainLooper()).idle()
            Snapshot.sendApplyNotifications()
            rule.mainClock.advanceTimeBy(16)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** The stored summary is read on background threads: waits for it in real time. */
    private fun awaitFleet() {
        val until = System.currentTimeMillis() + 10_000
        while (context.graph.fleet.summary.value == null) {
            check(System.currentTimeMillis() < until) { "the fleet never loaded" }
            Thread.sleep(5)
            step(16)
        }
    }

    private fun newIntent(intent: Intent, settleMs: Long = 2_000) {
        controller!!.newIntent(intent)
        step(settleMs)
    }

    private fun back(settleMs: Long = 1_500) {
        main().onBackPressedDispatcher.onBackPressed()
        step(settleMs)
    }

    private fun exists(matcher: SemanticsMatcher): Boolean = rule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()

    /** The clone screen's eyebrow: its state and ticket. */
    private fun eyebrow(text: String) = hasText(text)

    /** The clone screen's Sessions button. */
    private val cloneScreen = hasText("Sessions") and hasClickAction()

    /** The sessions list's header, not the clone screen's Sessions button. */
    private val sessionsList = hasText("Sessions") and hasClickAction().not()

    private val fleet = hasText("need you")

    private fun assertFleet() {
        assertTrue("the fleet", exists(fleet))
        assertTrue("no clone over the fleet", !exists(cloneScreen))
    }

    private fun assertClone(eyebrow: String) {
        assertTrue("the clone screen", exists(cloneScreen))
        assertTrue(eyebrow, exists(eyebrow(eyebrow)))
        assertTrue("not the sessions list", !exists(sessionsList))
    }

    private fun assertSessions(title: String) {
        assertTrue("the sessions list", exists(sessionsList))
        assertTrue(title, exists(hasText(title)))
        assertTrue("no clone screen", !exists(cloneScreen))
    }

    // --- Each form starts the app at the clone, over the fleet ---

    /** The complication's form: action, clone id and open-waiting extras. */
    @Test fun theCloneExtrasOpenTheCloneOverTheFleet() {
        launch(DeepLink.openClone(context, "we-155"))
        assertClone("Needs you · WE-155")
        back()
        assertFleet()
    }

    /** With its waiting session: the clone, then Sessions over it, which opens that one session. */
    @Test fun openWaitingStacksSessionsOverTheClone() {
        launch(DeepLink.openClone(context, "we-142", openWaiting = true))
        assertSessions("Fix login redirect")
        back()
        assertClone("Needs you · WE-142")
        back()
        assertFleet()
    }

    /** The tile's form when several need you: a component and one boolean extra, no action. */
    @Test fun theAttentionExtraOpensTheFleetsFirstRow() {
        val intent = Intent().setComponent(ComponentName(context, MainActivity::class.java)).putExtra(DeepLink.EXTRA_OPEN_ATTENTION, true)
        // we-155 first: it has no waiting session, so the clone screen shows.
        launch(intent, ShotData.fleet.copy(attention = listOf("we-155", "we-142")))
        assertClone("Needs you · WE-155")
        back()
        assertFleet()
    }

    /** The watch face's form: a launch through the alias, resolved by the package manager. */
    @Test fun theAliasOpensTheFirstCloneAndItsWaitingSession() {
        store(ShotData.fleet)
        scenario = ActivityScenario.launch(Intent().setComponent(ComponentName(context.packageName, DeepLink.ATTENTION_ALIAS)))
        awaitFleet()
        step(2_000)
        assertSessions("Fix login redirect")
        back()
        assertClone("Needs you · WE-142")
        back()
        assertFleet()
    }

    /** The phone's "Open on watch": a VIEW intent with the clone link and nothing else. */
    @Test fun theViewLinkOpensTheClone() {
        launch(Intent(Intent.ACTION_VIEW, CloneLink.uri("we-161")).addCategory(Intent.CATEGORY_BROWSABLE))
        assertClone("Working · WE-161")
        back()
        assertFleet()
    }

    /** What a tap on [clone]'s Live Update starts: its notification's content intent. */
    private fun liveUpdateTap(clone: String): Intent {
        val now = 1_800_000_000_000L
        val run = LiveRun(clone, ShotData.fleet.clone(clone)!!.displayTitle, id = now - 60_000, sentAt = now - 15_000, deadline = now + LiveRuns.TIMEOUT_MS)
        val n = LiveUpdateNotifier(context) { true }.build(run, now, promoted = true)
        return shadowOf(n.contentIntent).savedIntent
    }

    /** A tap on a Live Update: the clone the agent works in, over the fleet. The intent has no task flags. */
    @Test fun aLiveUpdateTapOpensItsClone() {
        val tap = liveUpdateTap("we-161")
        assertEquals(0, tap.flags and (Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        launch(tap)
        assertClone("Working · WE-161")
        back()
        assertFleet()
    }

    /** The app runs, deep in another clone's sessions: the tap reaches it through onNewIntent and opens the clone. */
    @Test fun aLiveUpdateTapReachesTheRunningApp() {
        launch(DeepLink.openClone(context, "we-142", openWaiting = true))
        assertSessions("Fix login redirect")
        newIntent(liveUpdateTap("we-161"))
        assertClone("Working · WE-161")
        back()
        assertFleet()
    }

    @Test fun aPlainLaunchShowsTheFleet() {
        launch(Intent(context, MainActivity::class.java))
        assertFleet()
    }

    // --- Links the fleet cannot follow ---

    @Test fun attentionWithNothingThatNeedsYouStaysOnTheFleet() {
        launch(DeepLink.openAttention(context), ShotData.fleet.copy(attention = emptyList()))
        assertFleet()
        assertTrue(!exists(hasText("Waiting for the fleet")))
    }

    @Test fun aCloneTheFleetDoesNotHaveStaysOnTheFleetAndSaysSo() {
        launch(DeepLink.openClone(context, "we-999"), settleMs = 1_000)
        assertFleet()
        assertTrue(exists(hasText("No clone we-999")))
        step(LINK_NOTICE_MS)
        assertTrue("the notice goes", !exists(hasText("No clone we-999")))
    }

    /** No summary stored yet: the link waits, says so after a moment, and opens once it comes. */
    @Test fun aLinkBeforeTheFleetLoadsWaitsForIt() {
        launch(DeepLink.openClone(context, "we-155"), fleet = null, settleMs = 100)
        assertTrue("silent for a moment", !exists(hasText("Waiting for the fleet")))
        step(WAIT_NOTICE_MS + 200)
        assertTrue(exists(hasText("Waiting for the fleet")))
        store(ShotData.fleet)
        awaitFleet()
        step(1_500)
        assertClone("Needs you · WE-155")
        assertTrue(!exists(hasText("Waiting for the fleet")))
        back()
        assertFleet()
    }

    @Test fun aLinkThatNoFleetAnswersGivesUp() {
        launch(DeepLink.openClone(context, "we-155"), fleet = null, settleMs = 100)
        step(LINK_WAIT_MS + 200)
        assertTrue(exists(hasText("No fleet data yet")))
        assertTrue(!exists(cloneScreen))
    }

    /** The operator goes to Settings while the link waits: the fleet arriving later leaves them there. */
    @Test fun aWaitingLinkDropsWhenTheOperatorMovesOn() {
        launch(DeepLink.openClone(context, "we-155"), fleet = null, settleMs = WAIT_NOTICE_MS + 200)
        rule.onNode(hasContentDescription("Settings") and hasClickAction()).performClick()
        step(1_000)
        store(ShotData.fleet)
        awaitFleet()
        step(1_500)
        assertTrue("still in Settings", !exists(fleet))
        assertTrue(!exists(cloneScreen))
    }

    /** The operator leaves the app while the link waits: coming back later shows the fleet. */
    @Test fun aWaitingLinkDropsWhenTheAppStops() {
        launch(DeepLink.openClone(context, "we-155"), fleet = null, settleMs = 100)
        controller!!.pause().stop()
        store(ShotData.fleet)
        awaitFleet()
        controller!!.restart().start().resume()
        step(1_500)
        assertFleet()
        assertTrue(!exists(hasText("Waiting for the fleet")))
    }

    // --- New links while the app runs ---

    /** Deep in a sessions list, a link to another clone pops back to the fleet and opens it there. */
    @Test fun aNewLinkLeavesADeepScreenForTheFleet() {
        launch(DeepLink.openClone(context, "we-142", openWaiting = true))
        assertSessions("Fix login redirect")
        newIntent(Intent(Intent.ACTION_VIEW, CloneLink.uri("we-161")).addCategory(Intent.CATEGORY_BROWSABLE))
        assertClone("Working · WE-161")
        back()
        assertFleet()
    }

    /** One clone open, a link to another: it replaces the first, and back goes to the fleet. */
    @Test fun aNewLinkReplacesTheOpenClone() {
        launch(DeepLink.openClone(context, "we-161"))
        newIntent(DeepLink.openClone(context, "we-155"))
        assertClone("Needs you · WE-155")
        assertTrue(!exists(eyebrow("Working · WE-161")))
        back()
        assertFleet()
    }

    @Test fun theSameLinkTwiceOpensTwice() {
        launch(DeepLink.openClone(context, "we-155"))
        back()
        assertFleet()
        newIntent(DeepLink.openClone(context, "we-155"))
        assertClone("Needs you · WE-155")
    }

    /** The usual path: the app sits stopped behind the watch face, and a tap brings it back. */
    @Test fun aLinkToAStoppedAppOpensWhenItComesBack() {
        launch(Intent(context, MainActivity::class.java))
        controller!!.pause().stop()
        controller!!.newIntent(DeepLink.openClone(context, "we-155"))
        controller!!.restart().start().resume()
        step(2_000)
        assertClone("Needs you · WE-155")
    }

    /** A plain launch over an open clone, as from the launcher: the app stays where it was. */
    @Test fun aPlainNewIntentLeavesTheScreenAsItIs() {
        launch(DeepLink.openClone(context, "we-155"))
        newIntent(Intent(context, MainActivity::class.java))
        assertClone("Needs you · WE-155")
    }

    /** A recreated activity keeps its screen, and does not follow its first link again. */
    @Test fun aRecreatedActivityDoesNotFollowItsLinkAgain() {
        launch(DeepLink.openClone(context, "we-155"))
        back()
        assertFleet()
        controller!!.recreate()
        step(2_000)
        assertFleet()
    }

    // --- The open motion ---

    /** The clone title's bounds in the open clone screen, not the fleet card's. */
    private fun cloneTitle(title: String): Rect =
        rule.onAllNodes(hasText(title) and hasClickAction().not()).fetchSemanticsNodes().single().boundsInRoot

    private fun cardTitle(title: String): Rect =
        rule.onNode(hasText(title) and hasClickAction()).fetchSemanticsNode().boundsInRoot

    /**
     * The fleet stands still on screen: the clone grows out of its card, as a tap opens it. Its
     * title starts on the card's and flies to its place.
     */
    @Test fun aLinkToTheShownFleetGrowsTheCloneOutOfItsCard() {
        launch(Intent(context, MainActivity::class.java))
        val card = cardTitle("Fix login redirect")
        controller!!.newIntent(Intent(Intent.ACTION_VIEW, CloneLink.uri("we-142")))
        step(32)
        val early = cloneTitle("Fix login redirect")
        step(1_500)
        val settled = cloneTitle("Fix login redirect")
        assertTrue("starts at the card: $early, card $card, settled $settled", abs(early.top - card.top) < abs(early.top - settled.top))
        assertClone("Needs you · WE-142")
    }

    /** A link that starts the app: the fleet's cards are still rising, so the clone fades in where it stays. */
    @Test fun aColdLinkFadesTheCloneIn() {
        store(ShotData.fleet)
        controller = Robolectric.buildActivity(MainActivity::class.java, Intent(Intent.ACTION_VIEW, CloneLink.uri("we-142"))).setup()
        awaitFleet()
        step(48)
        val early = cloneTitle("Fix login redirect")
        step(1_500)
        val settled = cloneTitle("Fix login redirect")
        assertTrue("near its place: $early, settled $settled", abs(early.center.y - settled.center.y) < settled.height)
    }
}
