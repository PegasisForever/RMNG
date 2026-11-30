package dev.rmng.watch.wear.ui

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.shots.ShotData
import dev.rmng.watch.wear.ui.motion.KeepTicking
import dev.rmng.watch.wear.ui.motion.LiveClock
import dev.rmng.watch.wear.ui.motion.LocalLiveClock
import dev.rmng.watch.wear.ui.motion.ProvideLiveClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** What keeps a screen from recomposing when nothing it shows has changed. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class RecompositionTest {
    @get:Rule val rule = createComposeRule()

    private var cardPasses = 0

    @Composable
    private fun Card(row: CloneRow) {
        SideEffect { cardPasses++ }
        BasicText(row.displayTitle)
    }

    /**
     * Each summary decode makes new model instances. With the shared models stable
     * (wear/compose-stability.conf), a card given an equal instance skips.
     */
    @Test fun anEqualSharedModelSkipsRecomposition() {
        var tick by mutableIntStateOf(0)
        rule.setContent {
            BasicText("pass $tick")
            Card(ShotData.clones[0].copy())
        }
        rule.waitForIdle()
        repeat(3) {
            tick++
            rule.waitForIdle()
        }
        assertEquals(1, cardPasses)
    }

    /**
     * A screen's clock pauses while another screen covers it and goes on from where it stopped.
     * It stays one instance, so the dots and rings that read it do not recompose on the flip.
     */
    @Test fun theClockSurvivesCover() {
        var enabled by mutableStateOf(true)
        val clocks = mutableListOf<LiveClock>()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            ProvideLiveClock(enabled = enabled) { ClockReader { clocks += it } }
        }
        rule.mainClock.advanceTimeBy(200)
        val clock = clocks.single()
        val ran = clock.millis
        assertTrue("ran $ran ms", ran > 0)

        enabled = false
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(32)
        val paused = clock.millis
        rule.mainClock.advanceTimeBy(500)
        assertEquals(paused, clock.millis)

        enabled = true
        Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(200)
        val resumed = clock.millis - paused
        assertTrue("went on by $resumed ms", resumed in 1..200)
        assertEquals(listOf(clock), clocks)
    }

    /** [rememberNow] reads the clock once per [NOW_PERIOD_MS], and the value holds still between reads. */
    @Test fun nowHoldsStillBetweenReads() {
        var wall = 1_000L
        val seen = mutableListOf<Long>()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val now = rememberNow(clock = { wall })
            SideEffect { seen += now }
        }
        rule.mainClock.advanceTimeBy(16)
        wall = 2_000L
        rule.mainClock.advanceTimeBy(NOW_PERIOD_MS - 500)
        assertEquals(listOf(1_000L), seen.distinct())
        rule.mainClock.advanceTimeBy(1_000)
        assertEquals(listOf(1_000L, 2_000L), seen.distinct())
    }
}

/** A moving part: it keeps the screen's clock ticking and reports each pass with the clock it read. */
@Composable
private fun ClockReader(onPass: (LiveClock) -> Unit) {
    val clock = LocalLiveClock.current ?: return
    KeepTicking(clock)
    SideEffect { onPass(clock) }
}
