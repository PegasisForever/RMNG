package dev.rmng.watch.wear.ui.motion

import androidx.compose.animation.core.SnapSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TweenSpec
import androidx.compose.ui.unit.IntOffset
import dev.rmng.watch.wear.ui.theme.AmbientInk
import dev.rmng.watch.wear.ui.theme.RmngColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AmbientMotionTest {
    /** In ambient every animation lands in one frame, whatever the screen asks for. */
    @Test fun everySpecSnaps() {
        val m = MotionSpec.Ambient
        assertTrue(m.reduced)
        listOf(m.snappy<Float>(), m.settle<Float>(), m.bouncy<Float>(), m.flow<Float>(), m.enter<Float>(), m.exit<Float>(), m.timed<Float>(400), m.pop<Float>())
            .forEach { assertTrue("$it", it is SnapSpec) }
        assertTrue(m.materialScheme().defaultSpatialSpec<Float>() is SnapSpec)
        assertTrue(m.materialScheme().slowEffectsSpec<Float>() is SnapSpec)
        assertEquals(0, m.stagger(5))
        assertEquals(0f, m.travel(24f))
    }

    @Test fun theOtherSpecsKeepTheirMotion() {
        assertTrue(MotionSpec.Full.settle<Float>() is SpringSpec)
        assertTrue(MotionSpec.Reduced.settle<Float>() is TweenSpec)
        assertNotEquals(MotionSpec.Reduced, MotionSpec.Ambient)
        assertEquals(MotionSpec(reduced = true, instant = true), MotionSpec.Ambient)
    }
}

class BurnInShiftTest {
    /** Nine positions, centered first, each within [BURN_IN_SHIFT_PX], then again from the start. */
    @Test fun stepsAroundASquare() {
        val steps = (0 until 9).map { burnInShift(it) }
        assertEquals(IntOffset.Zero, steps[0])
        assertEquals(9, steps.toSet().size)
        steps.forEach { assertTrue("$it", kotlin.math.abs(it.x) <= BURN_IN_SHIFT_PX && kotlin.math.abs(it.y) <= BURN_IN_SHIFT_PX) }
        assertEquals(steps[1], burnInShift(10))
    }

    /** A step never takes more than the margin the lit parts keep from the bezel. */
    @Test fun aStepStaysInsideTheMargin() {
        assertTrue(BURN_IN_SHIFT_PX < AMBIENT_EDGE_PX)
    }
}

class AmbientInkTest {
    @Test fun aFillBecomesAnOutlineInItsHue() {
        assertEquals(RmngColors.Attn, AmbientInk.line(RmngColors.AttnDeep))
        assertEquals(RmngColors.Mine, AmbientInk.line(RmngColors.Mine))
        assertEquals(RmngColors.Mine, AmbientInk.line(RmngColors.MineDeep))
        assertEquals(RmngColors.Wait, AmbientInk.line(RmngColors.WaitFill))
        assertEquals(RmngColors.Wait, AmbientInk.line(RmngColors.WaitDeep))
        assertEquals(RmngColors.Work, AmbientInk.line(RmngColors.WorkTx))
        assertEquals(RmngColors.Idle, AmbientInk.line(RmngColors.Surface))
        assertEquals(RmngColors.Idle, AmbientInk.line(RmngColors.SurfaceLow))
    }

    /** Dark ink on a bright fill would vanish on black: it takes the outline's color. Light ink stays. */
    @Test fun darkInkTakesTheOutlineColor() {
        assertEquals(RmngColors.Mine, AmbientInk.on(RmngColors.Mine, RmngColors.OnMine))
        assertEquals(RmngColors.Wait, AmbientInk.on(RmngColors.WaitFill, RmngColors.WaitDeep))
        assertEquals(RmngColors.Work, AmbientInk.on(RmngColors.WorkTx, RmngColors.Bg))
        assertEquals(RmngColors.WaitTx, AmbientInk.on(RmngColors.WaitDeep, RmngColors.WaitTx))
        assertEquals(RmngColors.OnAttnDeep, AmbientInk.on(RmngColors.AttnDeep, RmngColors.OnAttnDeep))
        assertEquals(RmngColors.OnSurface, AmbientInk.on(RmngColors.Surface, RmngColors.OnSurface))
    }
}
