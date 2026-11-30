package dev.rmng.watch.phone.widget

import android.graphics.Bitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import dev.rmng.watch.phone.FleetSnapshot
import dev.rmng.watch.phone.RingKind
import dev.rmng.watch.phone.ui.RmngColors
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** The ring bitmap's segments: their order, colors and gaps, read back pixel by pixel. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RingBitmapTest {
    private val size = 600
    private val stroke = 42f
    private val center = size / 2f
    private val radius = center - stroke / 2f - stroke * 0.28f
    private val kinds = FleetSnapshot.of(Sample.summary).clones.map { it.kind }

    /** The pixel at [deg] clockwise from 12 o'clock, [r] px from the center. */
    private fun Bitmap.at(deg: Float, r: Float = radius): Int {
        val t = Math.toRadians(deg.toDouble())
        return getPixel((center + r * sin(t)).roundToInt(), (center - r * cos(t)).roundToInt())
    }

    private fun hex(color: Color) = Integer.toHexString(color.toArgb())

    private fun assertColor(what: String, expected: Color, actual: Int) = assertEquals(what, hex(expected), Integer.toHexString(actual))

    @Test
    fun segmentsGoClockwiseFromTwelveInRingOrder() {
        val ring = RingBitmap.draw(kinds, size, stroke)
        assertEquals(size, ring.width)
        // Ten clones: 36 degrees each, the middle of segment i at 36 i + 18.
        assertColor("attention first", RmngColors.Attn, ring.at(18f))
        assertColor("attention", RmngColors.Attn, ring.at(54f))
        assertColor("working", RmngColors.Work, ring.at(90f))
        assertColor("idle", RmngColors.Idle, ring.at(270f))
        assertColor("offline last", RmngColors.Off, ring.at(342f))
        assertColor("the gap at 12 shows the track", RmngColors.Track, ring.at(0f))
        assertEquals("the middle is clear", 0, ring.getPixel(size / 2, size / 2))
    }

    @Test
    fun aCloneWithNoReadingIsHollow() {
        val ring = RingBitmap.draw(kinds, size, stroke)
        val hair = stroke * 0.16f
        assertColor("the hollow segment's inside shows the track", RmngColors.Track, ring.at(306f))
        assertColor("its inner edge", RmngColors.Wait, ring.at(306f, radius - stroke / 2f + hair / 2f))
        assertColor("its outer edge", RmngColors.Wait, ring.at(306f, radius + stroke / 2f - hair / 2f))
    }

    @Test
    fun inADenseRingSegmentsAreDotsAndNoReadingIsAHollowDot() {
        // 36 clones on a small ring: 8 degree segments, shorter than their round caps.
        val dense = List(36) { if (it == 0) RingKind.UNKNOWN else RingKind.WORKING }
        val ring = RingBitmap.draw(dense, 200, 14f)
        val c = 100f
        val r = c - 7f - 14f * 0.28f
        fun px(deg: Float, rr: Float = r): Int {
            val t = Math.toRadians(deg.toDouble())
            return ring.getPixel((c + rr * sin(t)).roundToInt(), (c - rr * cos(t)).roundToInt())
        }
        assertColor("a working dot", RmngColors.Work, px(15f * 10f - 5f))
        assertColor("the hollow dot's middle shows the track", RmngColors.Track, px(5f))
        // The rim is a 2 px hairline: anti-aliasing blends it with the track, so check its hue.
        val rim = px(5f, r + 14f * (8f / 9f) / 2f - 14f * 0.16f / 2f)
        val red = (rim shr 16) and 0xFF
        val green = (rim shr 8) and 0xFF
        val blue = rim and 0xFF
        assertTrue("the hollow dot's rim is amber: ${Integer.toHexString(rim)}", red > 0x80 && red > green && green > blue)
    }

    @Test
    fun attentionSegmentsAreWider() {
        val ring = RingBitmap.draw(kinds, size, stroke)
        // Attention is stroke * 1.28 wide: its half reaches stroke * 0.64 from the middle line.
        val edge = radius + stroke * 0.57f
        assertColor("attention reaches past the stroke", RmngColors.Attn, ring.at(18f, edge))
        assertColor("working does not", Color.Transparent, ring.at(90f, edge))
    }

    @Test
    fun oneCloneIsAFullRingAndNoneIsTheTrack() {
        val one = RingBitmap.draw(listOf(RingKind.WORKING), size, stroke)
        assertColor("no gap", RmngColors.Work, one.at(0f))
        assertColor("no gap", RmngColors.Work, one.at(180f))
        val none = RingBitmap.draw(emptyList(), size, stroke)
        assertColor("track", RmngColors.Track, none.at(90f))
    }

    @Test
    fun theBitmapIsCappedAndTheStrokeScalesWithIt() {
        val big = RingBitmap.draw(kinds, 1_280, 1_280 * 0.07f)
        assertEquals(RingBitmap.MAX_PX, big.width)
        val c = big.width / 2f
        val r = c - c * 0.07f - c * 0.07f * 0.56f
        val t = Math.toRadians(90.0)
        assertColor("working at 3 o'clock", RmngColors.Work, big.getPixel((c + r * sin(t)).roundToInt(), (c - r * cos(t)).roundToInt()))
    }
}
