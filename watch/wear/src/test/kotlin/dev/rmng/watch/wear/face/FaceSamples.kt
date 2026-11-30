package dev.rmng.watch.wear.face

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import androidx.wear.watchface.complications.data.ComplicationType
import dev.rmng.watch.wear.complication.AttentionComplication
import dev.rmng.watch.wear.core.GlanceModel
import kotlin.math.cos
import kotlin.math.sin

/** Slot data for the face's screenshots: RMNG's own data, and stand-ins for system providers. */
internal object FaceSamples {
    const val RING = 0
    const val COUNT = 1
    const val LEFT = 2
    const val RIGHT = 3
    const val BOTTOM = 4

    /** A battery, upright, 82% full. */
    val battery = FaceIcon { c, b, color ->
        val w = b.width()
        val h = b.height()
        val line = w * 0.1f
        val body = RectF(b.left + w * 0.3f, b.top + h * 0.18f, b.right - w * 0.3f, b.bottom - h * 0.04f)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        c.drawRect(b.centerX() - w * 0.1f, b.top + h * 0.06f, b.centerX() + w * 0.1f, body.top, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = line
        c.drawRoundRect(body, line, line, p)
        p.style = Paint.Style.FILL
        val inner = RectF(body.left + line * 1.5f, body.top + line * 1.5f, body.right - line * 1.5f, body.bottom - line * 1.5f)
        inner.top = inner.bottom - inner.height() * 0.82f
        c.drawRect(inner, p)
    }

    /** Two footprints. */
    val steps = FaceIcon { c, b, color ->
        val w = b.width()
        val h = b.height()
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        fun foot(cx: Float, cy: Float) {
            c.drawOval(RectF(cx - w * 0.12f, cy - h * 0.2f, cx + w * 0.12f, cy + h * 0.1f), p)
            c.drawOval(RectF(cx - w * 0.09f, cy + h * 0.14f, cx + w * 0.09f, cy + h * 0.28f), p)
        }
        foot(b.left + w * 0.32f, b.top + h * 0.56f)
        foot(b.left + w * 0.68f, b.top + h * 0.36f)
    }

    val batterySlot = SlotData(
        "RANGED_VALUE",
        mapOf("RANGED_VALUE_VALUE" to 82.0, "RANGED_VALUE_MIN" to 0.0, "RANGED_VALUE_MAX" to 100.0, "TEXT" to "82%", "TITLE" to ""),
        battery,
    )

    val stepsSlot = SlotData("SHORT_TEXT", mapOf("TEXT" to "6,240", "TITLE" to ""), steps)

    /** RMNG's three default slots, filled by the app's complication code for [g]. */
    fun rmng(context: Context, g: GlanceModel): Map<Int, SlotData> {
        fun data(type: ComplicationType) = SlotData.of(context, checkNotNull(AttentionComplication.data(context, type, g, tap = false)))
        return mapOf(
            RING to data(ComplicationType.WEIGHTED_ELEMENTS),
            COUNT to data(ComplicationType.SHORT_TEXT),
            BOTTOM to data(ComplicationType.LONG_TEXT),
        )
    }

    /** Every default slot filled: RMNG's, the battery and the step count. */
    fun slots(context: Context, g: GlanceModel = AttentionComplication.PREVIEW): Map<Int, SlotData> =
        rmng(context, g) + mapOf(LEFT to batterySlot, RIGHT to stepsSlot)
}

/** Pixel checks on a rendered face. */
internal object FacePixels {
    /** A pixel is lit when any channel is over 12 of 255, so antialiased edges count too. */
    fun lit(c: Int): Boolean = Color.alpha(c) > 0 && maxOf(Color.red(c), Color.green(c), Color.blue(c)) > 12

    /** The share of the round face's pixels that are lit. */
    fun litRatio(b: Bitmap): Double {
        val r = b.width / 2.0
        var inside = 0
        var on = 0
        for (y in 0 until b.height) for (x in 0 until b.width) {
            val dx = x + 0.5 - r
            val dy = y + 0.5 - r
            if (dx * dx + dy * dy > r * r) continue
            inside++
            if (lit(b.getPixel(x, y))) on++
        }
        return on.toDouble() / inside
    }

    /** The largest square of lit pixels, in pixels per side: how thick the widest fill is. */
    fun largestLitSquare(b: Bitmap): Int {
        val w = b.width
        val prev = IntArray(w + 1)
        val cur = IntArray(w + 1)
        var best = 0
        for (y in 0 until b.height) {
            for (x in 0 until w) {
                cur[x + 1] = if (lit(b.getPixel(x, y))) minOf(prev[x], prev[x + 1], cur[x]) + 1 else 0
                best = maxOf(best, cur[x + 1])
            }
            cur.copyInto(prev)
        }
        return best
    }

    /** The pixel at [degrees] clockwise from 12 o'clock and [radius] from the center, in face units. */
    fun at(b: Bitmap, degrees: Double, radius: Double, faceSize: Double = 450.0): Int {
        val s = b.width / faceSize
        val a = Math.toRadians(degrees)
        val x = (faceSize / 2 + radius * sin(a)) * s
        val y = (faceSize / 2 - radius * cos(a)) * s
        return b.getPixel(x.toInt(), y.toInt())
    }

    /** Whether [a] is within [tolerance] of [b] in every channel. */
    fun near(a: Int, b: Int, tolerance: Int = 24): Boolean =
        kotlin.math.abs(Color.red(a) - Color.red(b)) <= tolerance &&
            kotlin.math.abs(Color.green(a) - Color.green(b)) <= tolerance &&
            kotlin.math.abs(Color.blue(a) - Color.blue(b)) <= tolerance

    /** Whether any pixel in the face-unit rectangle is within [tolerance] of [color]. */
    fun anyNear(b: Bitmap, left: Int, top: Int, right: Int, bottom: Int, color: Int, tolerance: Int = 24, faceSize: Double = 450.0): Boolean {
        val s = b.width / faceSize
        for (y in (top * s).toInt() until (bottom * s).toInt()) for (x in (left * s).toInt() until (right * s).toInt()) {
            if (near(b.getPixel(x, y), color, tolerance)) return true
        }
        return false
    }

    /** The lit pixels' bounding rows within the face-unit radius [maxRadius], in face units. */
    fun litRows(b: Bitmap, maxRadius: Double, faceSize: Double = 450.0): IntRange? {
        val s = b.width / faceSize
        var top = -1
        var bottom = -1
        for (y in 0 until b.height) for (x in 0 until b.width) {
            val dx = (x + 0.5) / s - faceSize / 2
            val dy = (y + 0.5) / s - faceSize / 2
            if (dx * dx + dy * dy > maxRadius * maxRadius || !lit(b.getPixel(x, y))) continue
            if (top < 0) top = y
            bottom = y
        }
        return if (top < 0) null else (top / s).toInt()..(bottom / s).toInt()
    }
}
