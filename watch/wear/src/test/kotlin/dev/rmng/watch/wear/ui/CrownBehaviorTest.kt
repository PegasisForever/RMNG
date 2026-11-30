package dev.rmng.watch.wear.ui

import android.view.View
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.foundation.rotary.RotaryScrollableBehavior
import dev.rmng.watch.wear.core.Link
import dev.rmng.watch.wear.data.FleetLive
import dev.rmng.watch.wear.net.LinkStatus
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.shots.ShotData
import dev.rmng.watch.wear.shots.Watch
import dev.rmng.watch.wear.ui.theme.RmngTheme
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The crown on the app's lists: every crown event reaches the list, in the right direction,
 * also while the list's call site re-runs mid-turn. Robolectric plays no haptics: these tests
 * record what a list asks to play, and the feel is checked on the watch.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class CrownBehaviorTest {
    @get:Rule val rule = createComposeRule()

    private val now = 1_764_400_000_000L

    private val rowPx get() = with(rule.density) { ROW.roundToPx() }

    /** How far the plain list of [Rows] has scrolled, in px. */
    private fun position(state: TransformingLazyColumnState): Int {
        val first = state.layoutInfo.visibleItems.first()
        return first.index * rowPx - first.offset
    }

    /**
     * Turns the crown [events] times by [px], one event per 16 ms frame, after [before] each,
     * then waits for the spring and the fling to settle. Events sent in one block would share a
     * timestamp and collapse into one.
     */
    private fun turn(events: Int, px: Float, before: () -> Unit = {}) {
        repeat(events) {
            before()
            rule.onNode(hasScrollToIndexAction()).performRotaryScrollInput { rotateToScrollVertically(px) }
            rule.mainClock.advanceTimeBy(16)
        }
        rule.mainClock.advanceTimeBy(2_000)
    }

    /** 40 dp rows under the crown. [tick] is drawn in each row, so a new value re-runs the list's call site. */
    @Composable
    private fun Rows(state: TransformingLazyColumnState, tick: Int = 0, modifier: Modifier = Modifier, onCompose: () -> Unit = {}) {
        SideEffect { onCompose() }
        TransformingLazyColumn(
            state = state,
            verticalArrangement = Arrangement.spacedBy(0.dp),
            rotaryScrollableBehavior = rememberCrownBehavior(state),
            modifier = modifier.fillMaxSize(),
        ) {
            items(ROWS) { i -> Box(Modifier.fillMaxWidth().height(ROW)) { BasicText("row $i, pass $tick") } }
        }
    }

    /**
     * The library builds a new behavior on every call, and a new one restarts the gesture: 12
     * events of 20 px then move about 20 px. The remembered behavior keeps every px. This guards
     * [rememberCrownBehavior] against a library upgrade.
     */
    @Test fun aRecomposingListKeepsItsGlide() {
        lateinit var state: TransformingLazyColumnState
        var tick by mutableIntStateOf(0)
        var passes = 0
        rule.mainClock.autoAdvance = false
        rule.setContent {
            state = rememberTransformingLazyColumnState()
            Rows(state, tick) { passes++ }
        }
        rule.mainClock.advanceTimeBy(100)
        val start = position(state)
        val startPasses = passes
        turn(12, 20f) { tick++ }
        assertTrue("the list re-ran ${passes - startPasses} times", passes - startPasses >= 12)
        assertEquals(240, position(state) - start)
    }

    /** A wrapped behavior runs the crown backwards. Positive px are a forward turn, toward the end. */
    @Test fun aPositiveTurnMovesTowardTheEnd() {
        lateinit var state: TransformingLazyColumnState
        rule.mainClock.autoAdvance = false
        rule.setContent {
            state = rememberTransformingLazyColumnState(initialAnchorItemIndex = ROWS / 2)
            Rows(state)
        }
        rule.mainClock.advanceTimeBy(100)
        val start = position(state)
        turn(5, 20f)
        assertTrue("moved ${position(state) - start} px", position(state) - start > 0)
    }

    /**
     * The fleet moves the full crown distance. Its ring highlight watches the scroll, and that
     * must not re-run the list mid-turn.
     */
    @Test fun theFleetGlidesTheFullCrownDistance() {
        val scroll = ScrollRecorder()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            Watch {
                val state = rememberTransformingLazyColumnState()
                Box(Modifier.fillMaxSize().nestedScroll(scroll)) {
                    FleetView(ShotData.fleet, now - 60_000, FleetLive(Link.LIVE), LinkStatus.Phone("Pixel 10"), now, {}, {}, {}, state = state)
                }
            }
        }
        // The rows rise in and the counts roll up first.
        rule.mainClock.advanceTimeBy(1_600)
        turn(12, 20f)
        assertEquals(-240, scroll.consumed.roundToInt())
    }

    /**
     * The Haptics setting reaches every list through the theme. One behavior lives across
     * recompositions, and flipping the setting builds one without the system ticks.
     */
    @Test fun theHapticsSettingReachesTheBehavior() {
        var haptics by mutableStateOf(true)
        var tick by mutableIntStateOf(0)
        val seen = mutableListOf<Pair<Boolean, RotaryScrollableBehavior>>()
        rule.setContent {
            RmngTheme(crownTicks = haptics) {
                val state = rememberTransformingLazyColumnState()
                seen += LocalCrownTicks.current to rememberCrownBehavior(state)
                BasicText("pass $tick")
            }
        }
        rule.waitForIdle()
        repeat(3) {
            tick++
            rule.waitForIdle()
        }
        val on = seen.toList()
        haptics = false
        rule.waitForIdle()
        tick++
        rule.waitForIdle()
        val off = seen.drop(on.size)

        assertTrue(on.size >= 4)
        assertTrue(on.all { it.first })
        assertEquals(1, on.map { it.second }.distinct().size)
        assertTrue(off.isNotEmpty() && off.none { it.first })
        assertEquals(1, off.map { it.second }.distinct().size)
        assertNotSame(on.first().second, off.first().second)
    }

    /**
     * The crown counts as turning from its first event until it and its fling rest for 300 ms.
     * A finger down ends the turn at once.
     */
    @Config(shadows = [RotaryFlingShadow::class])
    @Test fun theCrownTurnsUntilItsFlingRests() {
        lateinit var state: TransformingLazyColumnState
        val input = CrownInput()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            state = rememberTransformingLazyColumnState(initialAnchorItemIndex = 2)
            LaunchedEffect(input) { input.run { state.isScrollInProgress } }
            Rows(state, modifier = Modifier.crownInput(input))
        }
        rule.mainClock.advanceTimeBy(100)
        assertFalse(input.turning)
        val start = position(state)
        repeat(8) {
            rule.onNode(hasScrollToIndexAction()).performRotaryScrollInput { rotateToScrollVertically(90f) }
            rule.mainClock.advanceTimeBy(16)
        }
        assertTrue(input.turning && input.fromCrown)
        assertTrue(input.lastPixels > 0f)
        var t = 0
        var stopped = -1
        var rested = -1
        while (t < 3_000 && rested < 0) {
            rule.mainClock.advanceTimeBy(16)
            t += 16
            if (stopped < 0 && !state.isScrollInProgress) stopped = t
            if (!input.turning) rested = t
        }
        // The fling carried the list past the crown's own distance, and it counted as the turn.
        assertTrue("moved ${position(state) - start} px", position(state) - start > 8 * 90)
        assertTrue("the fling ran until $stopped ms", stopped > 300)
        assertTrue("rested at $rested ms, the fling stopped at $stopped ms", rested >= stopped)

        rule.onNode(hasScrollToIndexAction()).performRotaryScrollInput { rotateToScrollVertically(40f) }
        rule.mainClock.advanceTimeBy(16)
        assertTrue(input.turning)
        rule.onNode(hasScrollToIndexAction()).performTouchInput { down(center) }
        rule.mainClock.advanceTimeBy(16)
        assertTrue(input.pressed)
        assertFalse(input.turning || input.fromCrown)
        rule.onNode(hasScrollToIndexAction()).performTouchInput { up() }
        rule.mainClock.advanceTimeBy(16)
        assertFalse(input.pressed)
    }

    /** What a card list plays through [LocalCrownFeedback]. */
    private class FeedbackRecorder : CrownFeedback {
        var items = 0
        val limits = mutableListOf<Boolean>()

        override fun item(deviceId: Int) {
            items++
        }

        override fun limit(deviceId: Int, atStart: Boolean) {
            limits += atStart
        }
    }

    /** [ROWS] 40 dp cards with a card list's crown, the theme playing into [feedback], the Haptics setting [haptics]. */
    @Composable
    private fun Cards(state: TransformingLazyColumnState, feedback: CrownFeedback, haptics: Boolean = true) {
        RmngTheme(crownTicks = haptics, crownFeedback = feedback) {
            val crown = rememberCardCrown(state)
            TransformingLazyColumn(
                state = state,
                verticalArrangement = Arrangement.spacedBy(0.dp),
                rotaryScrollableBehavior = crown.behavior,
                modifier = Modifier.fillMaxSize().then(crown.modifier),
            ) {
                items(ROWS) { i -> Box(Modifier.fillMaxWidth().height(ROW)) { BasicText("card $i") } }
            }
        }
    }

    /** Runs [frames] 16 ms frames and counts how often the row nearest the middle changes. */
    private fun middleChanges(state: TransformingLazyColumnState, frames: Int, before: (Int) -> Unit = {}): Int {
        var middle = middleKey(state)
        var changes = 0
        repeat(frames) {
            before(it)
            rule.mainClock.advanceTimeBy(16)
            val now = middleKey(state)
            if (now != middle) changes++
            middle = now
        }
        return changes
    }

    /** Turns the crown like [turn], counting the middle row's changes until the list settles. */
    private fun turnCounting(state: TransformingLazyColumnState, events: Int, px: Float): Int =
        middleChanges(state, events + SETTLE_FRAMES) {
            if (it < events) rule.onNode(hasScrollToIndexAction()).performRotaryScrollInput { rotateToScrollVertically(px) }
        }

    /** Jumps the list to [index] the way the app's own scrolls do. */
    private fun jump(state: TransformingLazyColumnState, index: Int) {
        rule.runOnUiThread { state.requestScrollToItem(index) }
        middleChanges(state, SETTLE_FRAMES)
    }

    /**
     * From API 36 a card list ticks once as each card passes the middle, only for the crown. A
     * push into an end bumps once per gesture.
     */
    @Test fun itemTicks() {
        lateinit var state: TransformingLazyColumnState
        val played = FeedbackRecorder()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            state = rememberTransformingLazyColumnState(initialAnchorItemIndex = ROWS / 2)
            Cards(state, played)
        }
        rule.mainClock.advanceTimeBy(100)

        val turned = turnCounting(state, 10, 40f)
        assertTrue("the middle changed $turned times", turned >= 4)
        assertEquals(turned, played.items)
        assertEquals(emptyList<Boolean>(), played.limits)

        val swiped = middleChanges(state, SETTLE_FRAMES) {
            if (it == 0) rule.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp() }
        }
        assertTrue("a swipe moved the middle $swiped times", swiped > 0)
        jump(state, ROWS - 1)
        assertEquals(turned, played.items)

        // One gesture runs into the end, a second one after a pause pushes again.
        turnCounting(state, 8, 40f)
        assertEquals(listOf(false), played.limits)
        turnCounting(state, 3, 40f)
        assertEquals(listOf(false, false), played.limits)

        jump(state, 0)
        turnCounting(state, 4, -40f)
        assertEquals(listOf(false, false, true), played.limits)
    }

    /** With the Haptics setting off, the crown moves the list in silence. */
    @Test fun noItemTicksWithHapticsOff() {
        assertEquals(0, ticksOfATurnToTheEnd(haptics = false))
    }

    /** On API 35 card lists keep the system's crown ticks and play none of their own. */
    @Config(sdk = [35])
    @Test fun noItemTicksBeforeApi36() {
        assertEquals(0, ticksOfATurnToTheEnd(haptics = true))
    }

    /** Everything a card list plays as the crown turns it 10 cards and then pushes past its end. */
    private fun ticksOfATurnToTheEnd(haptics: Boolean): Int {
        lateinit var state: TransformingLazyColumnState
        val played = FeedbackRecorder()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            state = rememberTransformingLazyColumnState(initialAnchorItemIndex = ROWS / 2)
            Cards(state, played, haptics)
        }
        rule.mainClock.advanceTimeBy(100)
        assertTrue(turnCounting(state, 10, 40f) >= 4)
        jump(state, ROWS - 1)
        turnCounting(state, 8, 40f)
        assertFalse(state.canScrollForward)
        return played.items + played.limits.size
    }

    /** The app plays the system's item and limit haptics from API 36, and none before. */
    @Test fun thePlatformFeedbackStartsAtApi36() {
        val feedback = CrownFeedback.platform(View(ApplicationProvider.getApplicationContext()))
        assertNotSame(CrownFeedback.Silent, feedback)
        feedback.item(0)
        feedback.limit(0, atStart = false)
    }

    @Config(sdk = [35])
    @Test fun noPlatformFeedbackBeforeApi36() {
        assertSame(CrownFeedback.Silent, CrownFeedback.platform(View(ApplicationProvider.getApplicationContext())))
    }

    /** Sums what the crown scrolled, as nested scroll reports it to the list's parents. */
    private class ScrollRecorder : NestedScrollConnection {
        var consumed = 0f

        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            this.consumed += consumed.y
            return Offset.Zero
        }
    }

    private companion object {
        val ROW = 40.dp
        const val ROWS = 60

        /** 2 s of frames: the spring and any fling come to rest. */
        const val SETTLE_FRAMES = 125
    }
}
