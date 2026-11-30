package dev.rmng.watch.wear.ui

import dev.rmng.watch.wear.face.FaceState
import dev.rmng.watch.wear.face.FaceState.Working.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the Settings entry shows and does in each state of the face install. */
class FaceEntryUiTest {
    private val every = listOf(
        FaceState.Checking,
        FaceState.Ready,
        FaceState.Working(Step.ADDING),
        FaceState.Working(Step.UPDATING),
        FaceState.Working(Step.ACTIVATING),
        FaceState.Installed(active = true, canActivate = false),
        FaceState.Installed(active = false, canActivate = true),
        FaceState.Installed(active = false, canActivate = false),
        FaceState.NeedsPermission(canAsk = true),
        FaceState.NeedsPermission(canAsk = false),
        FaceState.NoSlot,
        FaceState.Failed("The watch refused the face's token"),
    )

    private fun ui(state: FaceState) = FaceEntryUi.of(state)!!

    @Test fun hiddenShowsNoEntry() {
        assertNull(FaceEntryUi.of(FaceState.Hidden))
    }

    @Test fun theEntryIsNamedForItsAction() {
        assertEquals("Install RMNG watch face", ui(FaceState.Ready).label)
        assertEquals(FaceAction.INSTALL, ui(FaceState.Ready).action)
    }

    @Test fun workTakesNoTapAndSpins() {
        listOf(FaceState.Checking, FaceState.Working(Step.ADDING), FaceState.Working(Step.UPDATING), FaceState.Working(Step.ACTIVATING)).forEach {
            assertNull("$it", ui(it).action)
        }
        assertEquals(FaceMark.CHECKING, ui(FaceState.Checking).mark)
        assertEquals(FaceMark.BUSY, ui(FaceState.Working(Step.ADDING)).mark)
        assertEquals(3, Step.entries.map { ui(FaceState.Working(it)).label }.toSet().size)
    }

    @Test fun installedSaysWhetherTheFaceIsOnAndHowToPickIt() {
        with(ui(FaceState.Installed(active = true, canActivate = false))) {
            assertEquals(FaceMark.CHECK, mark)
            assertEquals(FaceAction.RECHECK, action)
        }
        assertEquals(FaceAction.ACTIVATE, ui(FaceState.Installed(active = false, canActivate = true)).action)
        with(ui(FaceState.Installed(active = false, canActivate = false))) {
            assertEquals(FaceAction.RECHECK, action)
            assertTrue(detail, detail.contains("Touch and hold"))
        }
    }

    @Test fun aMissingPermissionAsksOnceThenOpensSettings() {
        assertEquals(FaceAction.ASK_PERMISSION, ui(FaceState.NeedsPermission(canAsk = true)).action)
        with(ui(FaceState.NeedsPermission(canAsk = false))) {
            assertEquals(FaceAction.OPEN_SETTINGS, action)
            assertTrue(detail, detail.contains("settings"))
            assertEquals(FaceMark.ALERT, mark)
        }
    }

    @Test fun noSlotAndFailureRetryTheInstall() {
        assertEquals(FaceAction.INSTALL, ui(FaceState.NoSlot).action)
        assertEquals(FaceMark.ALERT, ui(FaceState.NoSlot).mark)
        with(ui(FaceState.Failed("The watch refused the face's token"))) {
            assertEquals("The watch refused the face's token", detail)
            assertEquals(FaceAction.INSTALL, action)
            assertEquals(FaceMark.CROSS, mark)
        }
    }

    /** The label holds two short lines and the detail three, on the 41 mm screen too. */
    @Test fun everyLineFitsTheButton() {
        every.map { ui(it) }.forEach {
            assertTrue(it.label, it.label.length <= 24)
            assertTrue(it.detail, it.detail.length <= 52)
        }
    }
}
