package dev.rmng.watch.wear.face

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import dev.rmng.watch.wear.core.AttentionLead
import dev.rmng.watch.wear.core.FleetGroups
import dev.rmng.watch.wear.core.GlanceModel
import dev.rmng.watch.wear.face.FacePixels.anyNear
import dev.rmng.watch.wear.face.FacePixels.at
import dev.rmng.watch.wear.face.FacePixels.near
import dev.rmng.watch.wear.face.FaceSamples.RING
import dev.rmng.watch.wear.shots.SHOT_DIR
import dev.rmng.watch.wear.shots.Screens
import dev.rmng.watch.wear.ui.theme.RmngColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDateTime
import kotlin.math.abs

/**
 * The RMNG watch face, drawn from `watchface/src/main/res/raw/watchface.xml` by [FaceRenderer]
 * with the app's own complication data, at the face's 450 px canvas size.
 *
 * Recording (`-Proborazzi.test.record=true`) writes `face-*.png` next to the app's shots and
 * rewrites the face's preview image. Every run checks that the committed preview still matches
 * the face.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class WatchFaceShots {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val renderer = FaceRenderer(context)
    private val recording = System.getProperty("roborazzi.test.record") == "true"

    private val preview = FaceFrame(slots = FaceSamples.slots(context))

    /** Nothing needs the operator: 4 working, 2 idle. */
    private val calm = GlanceModel(
        hasData = true, attention = 0, working = 4, idle = 2, total = 6, titles = emptyList(),
        groups = FleetGroups(attention = 0, working = 4, idle = 2, offline = 0),
    )

    /** 12 clones need the operator out of 31: the most text and the most segments. */
    private val busy = GlanceModel(
        hasData = true, attention = 12, working = 9, idle = 6, total = 31, titles = listOf("Migrate the ledger tail to workflows"),
        groups = FleetGroups(attention = 12, working = 9, idle = 6, offline = 4),
        lead = AttentionLead("we-200", "Migrate the ledger tail to workflows", oneWaiting = true),
    )

    private fun shot(name: String, frame: FaceFrame): Bitmap =
        renderer.render(frame).also { it.captureRoboImage("$SHOT_DIR/face-$name.png") }

    @Test fun previewImageIsTheFace() {
        val face = shot("preview", preview)
        if (recording) {
            FaceFiles.preview.outputStream().use { face.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        val committed = checkNotNull(BitmapFactory.decodeFile(FaceFiles.preview.path)) { "no ${FaceFiles.preview}" }
        assertEquals(face.width, committed.width)
        assertEquals(face.height, committed.height)
        var differ = 0
        for (y in 0 until face.height) for (x in 0 until face.width) {
            if (!near(face.getPixel(x, y), committed.getPixel(x, y), 24) || abs(Color.alpha(face.getPixel(x, y)) - Color.alpha(committed.getPixel(x, y))) > 24) differ++
        }
        assertTrue(
            "$differ pixels of ${FaceFiles.preview} differ from the face. Record the shots to update it.",
            differ <= face.width * face.height / 200,
        )
    }

    @Test fun ambientLightsAtMost15PercentWithOutlinesOnly() {
        val frames = mapOf(
            "ambient" to preview.copy(ambient = true),
            "ambient-busy-24h" to FaceFrame(ambient = true, time = LocalDateTime.of(2026, 11, 30, 20, 58), is24Hour = true, slots = FaceSamples.slots(context, busy)),
            "ambient-blue" to preview.copy(ambient = true, accent = "blue"),
            "ambient-battery" to preview.copy(ambient = true, slots = preview.slots + (RING to FaceSamples.batterySlot)),
        )
        for ((name, frame) in frames) {
            val face = shot(name, frame)
            val ratio = FacePixels.litRatio(face)
            assertTrue("$name lights ${"%.1f".format(ratio * 100)}% of the face", ratio <= 0.15)
            // The ring is 3 px and the digits' outline about 4 px, so no 6 px square is lit.
            val fill = FacePixels.largestLitSquare(face)
            assertTrue("$name has a lit square $fill px wide", fill < 6)
        }
        // The same checks on the interactive face find fills, so they can fail.
        assertTrue(FacePixels.largestLitSquare(renderer.render(preview)) >= 6)
    }

    @Test fun ambientKeepsOnlyTheRingAndTheTimeAndCentersTheTime() {
        val face = shot("ambient-preview", preview.copy(ambient = true))
        // Nothing lit between the ring and the time: no date, count, slots or bottom text.
        val rows = checkNotNull(FacePixels.litRows(face, maxRadius = 190.0))
        val middle = (rows.first + rows.last) / 2
        assertTrue("the time's ink spans $rows", abs(middle - 225) <= 8)
        assertTrue("the time's ink spans $rows", rows.last - rows.first < 110)
        // The ring stays, in its state colors.
        assertTrue(near(at(face, 40.0, 205.0), RmngColors.Attn.toArgb(), 40))
    }

    @Test fun ringShowsEachGroupInItsColorInTheTilesOrder() {
        val face = shot("preview-ring", preview)
        val ring = FaceFiles.face().descendants("PartDraw").single { it.getAttribute("name") == "ring_segments" }
        val arc = ring.children("Arc").single()
        val stroke = arc.children("WeightedStroke").single()
        val start = arc.getAttribute("startAngle").toDouble()
        val end = arc.getAttribute("endAngle").toDouble()
        val gap = stroke.getAttribute("discreteGap").toDouble()
        val radius = arc.getAttribute("width").toDouble() / 2
        // The preview fleet: 2 need you, 3 working, 3 idle, 1 offline.
        val weights = listOf(2.0, 3.0, 3.0, 1.0)
        val colors = listOf(RmngColors.Attn, RmngColors.Work, RmngColors.Idle, RmngColors.Off).map { it.toArgb() }
        val usable = end - start - gap * (weights.size - 1)
        var a = start
        weights.forEachIndexed { i, w ->
            val sweep = usable * w / weights.sum()
            val mid = at(face, a + sweep / 2, radius)
            assertTrue("segment $i at ${a + sweep / 2} degrees is #%08X".format(mid), near(mid, colors[i]))
            a += sweep
            if (i < weights.lastIndex) {
                // The track shows in the gap between two segments.
                val g = at(face, a + gap / 2, radius)
                assertTrue("the gap at ${a + gap / 2} degrees is #%08X".format(g), near(g, RmngColors.Track.toArgb(), 12))
            }
            a += gap
        }
    }

    @Test fun countIsRoseOnlyWhileAClonesNeedsYou() {
        val need = shot("preview-count", preview)
        assertTrue(anyNear(need, 150, 222, 300, 294, RmngColors.AttnHi.toArgb(), 8))
        assertTrue(anyNear(need, 150, 292, 300, 324, RmngColors.AttnTx.toArgb(), 8))

        val quiet = shot("calm", FaceFrame(slots = FaceSamples.slots(context, calm)))
        assertFalse(anyNear(quiet, 150, 222, 300, 324, RmngColors.AttnHi.toArgb(), 40))
        assertTrue(anyNear(quiet, 150, 222, 300, 294, RmngColors.OnSurface.toArgb(), 8))
        // No segment for an empty group: the ring is blue and grey.
        assertTrue(near(at(quiet, 90.0, 205.0), RmngColors.Work.toArgb()))
    }

    @Test fun beforeAnyDataTheRingIsOneGreySegmentAndTheCountIsCalm() {
        val face = shot("nodata", FaceFrame(slots = FaceSamples.slots(context, GlanceModel.EMPTY)))
        for (deg in listOf(45.0, 135.0, 225.0, 315.0)) {
            assertTrue("ring at $deg", near(at(face, deg, 205.0), RmngColors.Surface.toArgb(), 12))
        }
        assertFalse(anyNear(face, 150, 222, 300, 324, RmngColors.AttnHi.toArgb(), 40))
        assertTrue(anyNear(face, 150, 222, 300, 294, RmngColors.OnSurface.toArgb(), 8))
    }

    @Test fun withoutWeightedElementsTheRingShowsARangedValue() {
        val face = shot("battery-ring", preview.copy(slots = preview.slots + (RING to FaceSamples.batterySlot)))
        // 82%: lit to about 295 degrees in the accent, then the track.
        assertTrue(near(at(face, 150.0, 205.0), Color.parseColor("#FFF1F1F1")))
        assertTrue(near(at(face, 330.0, 205.0), RmngColors.Track.toArgb(), 12))
    }

    @Test fun accentColorsTheTimeAndDate() {
        val snow = renderer.render(preview)
        assertTrue(anyNear(snow, 25, 108, 425, 244, Color.parseColor("#FFF1F1F1"), 4))
        for ((option, time, date) in listOf(Triple("blue", "#FFDBEAFE", "#FF93C5FD"), Triple("emerald", "#FFD1FAE5", "#FF6EE7B7"))) {
            val face = shot("accent-$option", preview.copy(accent = option))
            assertTrue("$option time", anyNear(face, 25, 108, 425, 244, Color.parseColor(time), 4))
            assertTrue("$option date", anyNear(face, 125, 78, 325, 110, Color.parseColor(date), 4))
            assertFalse("$option time is not snow", anyNear(face, 25, 108, 425, 244, Color.parseColor("#FFF1F1F1"), 2))
        }
    }

    @Test fun busyFleetFitsItsSlots() {
        // The long title is cut with an ellipsis inside the bottom slot, which clips to its box.
        val face = shot("busy", FaceFrame(slots = FaceSamples.slots(context, busy)))
        assertTrue(anyNear(face, 130, 330, 320, 370, Color.parseColor("#FFC6C6C6"), 8))
        assertFalse(anyNear(face, 0, 371, 450, 380, Color.parseColor("#FFC6C6C6"), 8))
        assertNotNull(FacePixels.litRows(face, 190.0))
    }
}
