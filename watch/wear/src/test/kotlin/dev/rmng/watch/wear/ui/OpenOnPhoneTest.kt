package dev.rmng.watch.wear.ui

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.wear.core.Handoff
import dev.rmng.watch.wear.core.Line
import dev.rmng.watch.wear.core.PhoneReach
import dev.rmng.watch.wear.core.ToolState
import dev.rmng.watch.wear.io.Haptics
import dev.rmng.watch.wear.io.RemotePhoneOpener
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.shots.Watch
import dev.rmng.watch.wear.ui.motion.HapticChoreographer
import dev.rmng.watch.wear.ui.motion.LocalHaptics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Open on phone from the screenshot and from a long tool result, through a fake phone. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class OpenOnPhoneTest {
    @get:Rule val rule = createComposeRule()

    private val image = Bitmap.createBitmap(912, 570, Bitmap.Config.ARGB_8888).asImageBitmap()
    private lateinit var handoff: PhoneHandoffState

    private fun screenshot(phone: FakePhone, url: String? = "https://rmng.example.com", haptics: HapticChoreographer = HapticChoreographer.Silent) {
        rule.setContent {
            Watch {
                CompositionLocalProvider(LocalHaptics provides haptics) {
                    handoff = rememberPhoneHandoff(phone) { url }
                    ScreenshotView("we-142", ShotUi(image), onRefresh = {}, onOpenOnPhone = { handoff.open("we-142") })
                    HandoffDialogs(handoff)
                }
            }
        }
        rule.waitForIdle()
    }

    @Test fun theScreenshotsButtonOpensTheCloneOnThePhone() {
        val phone = FakePhone()
        screenshot(phone)
        rule.mainClock.autoAdvance = false
        rule.onNodeWithContentDescription(OPEN_ON_PHONE).performClick()
        rule.mainClock.advanceTimeBy(100)
        assertEquals(listOf("https://rmng.example.com/?clone=we-142"), phone.opened)
        assertEquals(Handoff.Opening, handoff.shown)
        // Material's dialog closes itself after its 4 s.
        rule.mainClock.advanceTimeBy(3_800)
        assertEquals(Handoff.Opening, handoff.shown)
        rule.mainClock.advanceTimeBy(200)
        assertEquals(Handoff.None, handoff.shown)
    }

    @Test fun aPhoneThatIsAwayIsSaidAtOnceWithAHeavyClick() {
        var plays = 0
        val haptics = HapticChoreographer(Haptics(ApplicationProvider.getApplicationContext()) { plays++; false })
        val phone = FakePhone(PhoneReach.AWAY)
        screenshot(phone, haptics = haptics)
        // The screen follows the phone's reach while it is started.
        assertEquals(PhoneReach.AWAY, handoff.reach)
        rule.onNodeWithContentDescription(OPEN_ON_PHONE).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Phone not connected").assertExists()
        assertEquals(emptyList<String>(), phone.opened)
        // The press click, then the failure's heavy click.
        assertEquals(2, plays)
    }

    @Test fun theReachFollowsThePhone() {
        val phone = FakePhone(PhoneReach.AWAY)
        screenshot(phone)
        phone.reachNow.value = PhoneReach.AVAILABLE
        rule.waitForIdle()
        assertEquals(PhoneReach.AVAILABLE, handoff.reach)
        rule.onNodeWithContentDescription(OPEN_ON_PHONE).performClick()
        rule.waitForIdle()
        assertEquals(1, phone.opened.size)
    }

    @Test fun noServerUrlSaysWhereToSetIt() {
        screenshot(FakePhone(), url = null)
        rule.onNodeWithContentDescription(OPEN_ON_PHONE).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("No server URL").assertExists()
        rule.onNodeWithText("Set it in Settings.").assertExists()
    }

    @Test fun aPhoneThatDoesNotOpenThePageSaysToCheckItsBrowser() {
        val phone = FakePhone().apply { answer = { throw java.io.IOException("refused") } }
        screenshot(phone)
        rule.onNodeWithContentDescription(OPEN_ON_PHONE).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Not opened").assertExists()
        rule.onNodeWithText("Check the phone has a browser.").assertExists()
    }

    private fun tool(result: String) = Line.Tool("t1", "Bash", "git diff", result, sidechain = false, agent = null, state = ToolState.DONE)

    @Test fun aClippedToolResultEndsWithOpenOnPhone() {
        var taps = 0
        rule.setContent {
            Watch {
                // The result is taller than the screen: the pill is below the fold.
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ToolChip(tool("+".repeat(RESULT_SHOWN + 1)), expanded = true, onToggle = {}, onOpenOnPhone = { taps++ })
                }
            }
        }
        rule.onNodeWithText(OPEN_ON_PHONE).performScrollTo().performClick()
        assertEquals(1, taps)
    }

    @Test fun aToolResultTheWatchShowsWholeHasNoOpenOnPhone() {
        rule.setContent {
            Watch {
                ToolChip(tool("+".repeat(RESULT_SHOWN)), expanded = true, onToggle = {}, onOpenOnPhone = {})
                // Folded, or with nowhere to open it, there is none either.
                ToolChip(tool("+".repeat(RESULT_SHOWN + 1)), expanded = false, onToggle = {}, onOpenOnPhone = {})
                ToolChip(tool("+".repeat(RESULT_SHOWN + 1)), expanded = true, onToggle = {})
            }
        }
        rule.onAllNodesWithText(OPEN_ON_PHONE).assertCountEquals(0)
    }

    @Test fun theRemoteIntentCarriesOnlyTheBrowsableView() {
        val intent = RemotePhoneOpener.intent("https://rmng.example.com/?clone=we-142")
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertEquals("https://rmng.example.com/?clone=we-142", intent.dataString)
    }
}
