package dev.rmng.watch.wear.shots

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onRoot
import androidx.wear.compose.foundation.AmbientModeManager
import androidx.wear.compose.foundation.LocalAmbientModeManager
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.TimeSource
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.rmng.watch.shared.AccountRow
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.HostAgentState
import dev.rmng.watch.shared.Provider
import dev.rmng.watch.shared.SessionCounts
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.ui.LocalTimeSource
import dev.rmng.watch.wear.ui.RmngTimeText
import dev.rmng.watch.wear.ui.motion.AmbientHost
import dev.rmng.watch.wear.ui.theme.RmngTheme

/** Robolectric qualifiers for the two round screens: 454 px (45 mm) and 408 px (41 mm). */
object Screens {
    const val LARGE = "w227dp-h227dp-small-notlong-round-watch-xhdpi-keyshidden-nonav"
    const val SMALL = "w192dp-h192dp-small-notlong-round-watch-340dpi-keyshidden-nonav"
}

/** Where the PNGs go. Gradle runs the tests from the module directory. */
const val SHOT_DIR = "build/outputs/roborazzi"

private object FixedTime : TimeSource {
    @Composable override fun currentTime(): String = "10:09"
}

/**
 * The app's theme, ambient host and scaffold with the time fixed at 10:09. [ambient] drives
 * ambient mode (a [dev.rmng.watch.wear.ui.FakeAmbientModeManager]): none keeps the screen
 * interactive.
 */
@Composable
fun Watch(ambient: AmbientModeManager? = null, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalAmbientModeManager provides ambient) {
        RmngTheme {
            CompositionLocalProvider(LocalTimeSource provides FixedTime) {
                AmbientHost {
                    AppScaffold(timeText = { RmngTimeText() }) { content() }
                }
            }
        }
    }
}

private val roundCrop = RoborazziOptions(recordOptions = RoborazziOptions.RecordOptions(applyDeviceCrop = true))

/** Captures the screen as `<name>.png`, cropped to the round display. */
fun ComposeContentTestRule.shot(name: String) {
    onRoot().captureRoboImage("$SHOT_DIR/$name.png", roborazziOptions = roundCrop)
}

/**
 * Captures every window as `<name>.png`, cropped to the round display: a dialog, which has a
 * window of its own, over the screen under it.
 */
fun ComposeContentTestRule.screenShot(name: String) {
    waitForIdle()
    captureScreenRoboImage("$SHOT_DIR/$name.png", roborazziOptions = roundCrop)
}

/**
 * [frames] for [screenShot]: every window at each time in [atMs], measured from now. A dialog's
 * window attaches on the main looper, outside the frames, so the clock steps one frame at a time
 * with the looper run between them. The dialog's animations then start on its first frame.
 */
fun ComposeContentTestRule.screenFrames(prefix: String, vararg atMs: Long) {
    Snapshot.sendApplyNotifications()
    var t = 0L
    for (ms in atMs) {
        while (t < ms) {
            val step = minOf(FRAME_MS, ms - t)
            mainClock.advanceTimeBy(step)
            waitForIdle()
            t += step
        }
        screenShot("$prefix-${ms}ms")
    }
}

private const val FRAME_MS = 16L

/**
 * Captures `<prefix>-<t>ms.png` at each time in [atMs], measured from now. The main clock must
 * not auto advance, so each frame is exactly the time asked for.
 *
 * State the test just wrote is applied first, as the app's main thread does at once: a screen
 * with nothing moving runs no frame loop, and would otherwise see the write a frame late.
 */
fun ComposeContentTestRule.frames(prefix: String, vararg atMs: Long) {
    Snapshot.sendApplyNotifications()
    var t = 0L
    for (ms in atMs) {
        if (ms > t) mainClock.advanceTimeBy(ms - t)
        t = ms
        shot("$prefix-${ms}ms")
    }
}

/** The fleet of the Main.dc.html mockup: 2 need you, 4 working, 2 idle, 1 offline. */
object ShotData {
    fun clone(
        id: String,
        title: String,
        state: CloneState,
        unread: Boolean = false,
        ticket: String? = null,
        activity: String? = null,
        sessions: SessionCounts? = null,
        muted: Boolean = false,
    ) = CloneRow(
        id = id,
        title = title,
        state = state,
        unread = unread,
        muted = muted,
        ticket = ticket,
        host = HostAgentState(busy = activity != null, activity = activity),
        sessions = sessions,
    )

    val clones = listOf(
        clone("we-142", "Fix login redirect", CloneState.IDLE, unread = true, ticket = "WE-142", sessions = SessionCounts(waiting = 1)),
        clone("we-155", "Usage reset banner", CloneState.IDLE, unread = true, ticket = "WE-155"),
        clone("we-160", "Ledger tail for workflows", CloneState.WORKING, activity = "⚙ cargo test -p ledger"),
        clone("we-161", "Watch summary route", CloneState.WORKING, ticket = "WE-161", activity = "⚙ Edit web.rs"),
        clone("we-163", "Session transcript view", CloneState.WORKING, sessions = SessionCounts(busy = 2)),
        clone("we-170", "Codex usage resets", CloneState.WORKING, ticket = "WE-170", sessions = SessionCounts(busy = 1)),
        clone("we-120", "Pixel Watch client", CloneState.IDLE, ticket = "WE-120", sessions = SessionCounts(idle = 1)),
        clone("we-118", "Tile previews", CloneState.UNKNOWN),
        clone("we-101", "Old desk theme", CloneState.OFFLINE),
    )

    val accounts = listOf(
        AccountRow("a1", Provider.CLAUDE, "work", d7 = 74.0, d7ResetsAt = "2026-12-04T09:00:00Z", fable = 31.0, resets = 1),
        AccountRow("a2", Provider.CLAUDE, "personal", d7 = 93.0, d7ResetsAt = "2026-12-01T18:00:00Z", fable = 60.0),
        AccountRow("a3", Provider.CLAUDE, "team", d7 = 41.0, d7ResetsAt = "2026-12-05T12:00:00Z"),
        AccountRow("a4", Provider.CODEX, "codex", d7 = 12.0, h5 = 30.0, d7ResetsAt = "2026-12-02T00:00:00Z"),
    )

    /** Twelve accounts: [accounts], then eight more, one with no reading and one off. */
    val manyAccounts = accounts + listOf(
        AccountRow("a5", Provider.CLAUDE, "research", d7 = 88.0, d7ResetsAt = "2026-12-03T06:00:00Z", fable = 44.0),
        AccountRow("a6", Provider.CLAUDE, "ops", d7 = 7.0, d7ResetsAt = "2026-12-06T09:00:00Z", fable = 2.0),
        AccountRow("a7", Provider.CODEX, "codex-2", d7 = 66.0, h5 = 95.0, d7ResetsAt = "2026-11-30T17:30:00Z"),
        AccountRow("a8", Provider.CLAUDE, "design-review-bot", d7 = 52.0, d7ResetsAt = "2026-12-09T09:00:00Z", fable = 20.0),
        AccountRow("a9", Provider.CLAUDE, "spare", d7 = null),
        AccountRow("a10", Provider.CLAUDE, "billing", d7 = 97.0, d7ResetsAt = "2026-12-01T02:00:00Z", fable = 81.0),
        AccountRow("a11", Provider.CODEX, "codex-3", d7 = 23.0, h5 = 10.0, d7ResetsAt = "2026-12-04T15:00:00Z", assignable = false),
        AccountRow("a12", Provider.CLAUDE, "nightly", d7 = 71.0, d7ResetsAt = "2026-12-02T21:00:00Z", fable = 35.0),
    )

    val fleet = WatchSummary(attention = listOf("we-142", "we-155"), clones = clones, accounts = accounts)

    /** we-161 stops working and wants the operator: 3 need you, and it moves up. */
    val fleetAlert = fleet.copy(
        attention = listOf("we-161", "we-142", "we-155"),
        clones = clones.map { if (it.id == "we-161") it.copy(state = CloneState.IDLE, unread = true, host = HostAgentState()) else it },
    )
}
