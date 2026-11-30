package dev.rmng.watch.wear.shots

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.Rec
import dev.rmng.watch.shared.RecKind
import dev.rmng.watch.shared.SessionEvent
import dev.rmng.watch.wear.core.Handoff
import dev.rmng.watch.wear.core.Line
import dev.rmng.watch.wear.ui.HandoffDialogs
import dev.rmng.watch.wear.ui.ScreenshotView
import dev.rmng.watch.wear.ui.SessionActions
import dev.rmng.watch.wear.ui.SessionView
import dev.rmng.watch.wear.ui.ShotUi
import dev.rmng.watch.wear.ui.VoiceUi
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Open on phone: the screenshot's button, a long tool result's pill, and the dialogs. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class OpenOnPhoneShots {
    @get:Rule val rule = createComposeRule()

    private var shown by mutableStateOf<Handoff>(Handoff.None)

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    /** The screenshot screen, with [shown] over it. Each dialog stays until the test moves on. */
    private fun screenshot() {
        rule.setContent {
            Watch {
                ScreenshotView("we-142", ShotUi(shotDesktop(dark = false)), onRefresh = {}, onOpenOnPhone = {})
                HandoffDialogs(shown, onDismiss = {})
            }
        }
        rule.mainClock.advanceTimeBy(900)
    }

    @Test fun screenshotButtons() {
        screenshot()
        rule.shot("phone-shot")
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun screenshotButtonsSmall() {
        screenshot()
        rule.shot("phone-shot-small")
    }

    /** The ring fills over 4 s, then the icon and its container swap colors. */
    @Test fun opening() {
        screenshot()
        shown = Handoff.Opening
        rule.screenFrames("phone-opening", 60, 250, 1500, 3000, 3800)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun openingSmall() {
        screenshot()
        shown = Handoff.Opening
        rule.screenFrames("phone-opening-small", 1500)
    }

    /** "Remove animations": no ring, and the icon stands still. */
    @Test fun openingReduced() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        android.provider.Settings.Global.putFloat(app.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        screenshot()
        shown = Handoff.Opening
        rule.screenFrames("phone-opening-reduced", 250, 3800)
    }

    @Test fun failures() {
        screenshot()
        shown = Handoff.NoPhone
        rule.screenFrames("phone-nophone", 150, 900)
        shown = Handoff.None
        rule.mainClock.advanceTimeBy(1_000)
        shown = Handoff.NoServer
        rule.screenFrames("phone-noserver", 900)
        shown = Handoff.None
        rule.mainClock.advanceTimeBy(1_000)
        shown = Handoff.NotOpened
        rule.screenFrames("phone-notopened", 900)
    }

    /** The 41 mm screen: each message's two lines fit inside the round. */
    @Config(qualifiers = Screens.SMALL)
    @Test fun failuresSmall() {
        screenshot()
        shown = Handoff.NoPhone
        rule.screenFrames("phone-nophone-small", 900)
        shown = Handoff.None
        rule.mainClock.advanceTimeBy(1_000)
        shown = Handoff.NoServer
        rule.screenFrames("phone-noserver-small", 900)
        shown = Handoff.None
        rule.mainClock.advanceTimeBy(1_000)
        shown = Handoff.NotOpened
        rule.screenFrames("phone-notopened-small", 900)
    }

    /** A `git diff` longer than the watch shows, opened: its last lines, then Open on phone. */
    private fun longResult() {
        val ui = SessionData.ui(
            SessionData.snapshot,
            SessionData.said,
            SessionEvent.Record(Rec(RecKind.TOOL, SessionData.NOW / 1000 - 250, "git diff crates/control-server/src/web.rs", tool = "Bash")),
            SessionEvent.Record(Rec(RecKind.RESULT, SessionData.NOW / 1000 - 248, DIFF)),
        )
        val tool = ui.lines.last { it is Line.Tool }.key
        rule.setContent {
            Watch {
                SessionView(
                    ui.toggle(tool), "49a5c1f2", SessionData.NOW, null, false, emptyList(), null, false, VoiceUi(),
                    SessionActions(openOnPhone = {}),
                )
            }
        }
        rule.mainClock.advanceTimeBy(1_500)
    }

    @Test fun longToolResult() {
        longResult()
        rule.shot("session-tool-phone")
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun longToolResultSmall() {
        longResult()
        rule.shot("session-tool-phone-small")
    }

    private companion object {
        val DIFF = buildString {
            appendLine("diff --git a/crates/control-server/src/web.rs b/crates/control-server/src/web.rs")
            appendLine("index 3f2a9c1..8be04d7 100644")
            appendLine("--- a/crates/control-server/src/web.rs")
            appendLine("+++ b/crates/control-server/src/web.rs")
            appendLine("@@ -52,6 +52,7 @@ pub fn router(state: AppState) -> Router {")
            appendLine("         .route(\"/api/state\", get(state_get))")
            appendLine("         .route(\"/api/stats\", get(stats_get))")
            appendLine("+        .route(\"/api/watch/summary\", get(watch_summary))")
            appendLine("         .route(\"/api/activate\", post(activate))")
            appendLine("@@ -410,6 +411,32 @@ async fn stats_get(State(s): State<AppState>) -> Json<Stats> {")
            appendLine("+/// The slim summary the watch reads: counts, the attention list and one row per clone.")
            appendLine("+async fn watch_summary(State(s): State<AppState>) -> Json<WatchSummary> {")
            appendLine("+    let state = s.state.read().await;")
            appendLine("+    let attention = state.attention();")
            appendLine("+    let clones = state.hosts.iter().map(WatchRow::from).collect();")
            appendLine("+    Json(WatchSummary { v: 1, attention, clones, accounts: s.accounts().await })")
            appendLine("+}")
            appendLine("+")
            appendLine("+#[cfg(test)]")
            appendLine("+mod watch_tests {")
            appendLine("+    use super::*;")
            appendLine("+")
            appendLine("+    #[tokio::test]")
            appendLine("+    async fn the_summary_lists_attention_first() {")
            appendLine("+        let s = AppState::fixture().await;")
            append("+        assert_eq!(watch_summary(State(s)).await.0.attention, vec![\"we-142\"]);")
        }
    }
}
