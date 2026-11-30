package dev.rmng.watch.phone.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.createBitmap
import dev.rmng.watch.phone.RingKind
import dev.rmng.watch.phone.ui.RmngColors
import dev.rmng.watch.phone.ui.slots
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * The fleet ring as a bitmap, for the widget: the app's [dev.rmng.watch.phone.ui.FleetRing] at
 * rest, as it draws with reduced motion. One segment per clone with 2 degree gaps from 12
 * o'clock, attention segments a little wider, a clone with no reading as a hollow segment.
 */
object RingBitmap {
    /** The largest side in px, which bounds the widget's bitmap memory. */
    const val MAX_PX = 640

    fun draw(kinds: List<RingKind>, sizePx: Int, strokePx: Float): Bitmap {
        val px = sizePx.coerceIn(1, MAX_PX)
        val stroke = strokePx * px / sizePx.coerceAtLeast(1)
        val bitmap = createBitmap(px, px)
        Canvas(bitmap).drawRing(kinds, px / 2f, stroke)
        return bitmap
    }

    private fun Canvas.drawRing(kinds: List<RingKind>, center: Float, stroke: Float) {
        val grow = stroke * 0.28f
        val radius = center - stroke / 2f - grow
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        paint.color = RmngColors.Track.toArgb()
        paint.strokeWidth = stroke
        drawCircle(center, center, radius, paint)

        slots(kinds.size).forEachIndexed { i, (startDeg, sweep) ->
            val kind = kinds[i]
            val color = RmngColors.ring(kind)
            val width = if (kind == RingKind.ATTENTION) stroke + grow else stroke
            val start = startDeg - 90f
            val cap = degreesOf(width / 2f, radius)
            val hair = stroke * 0.16f
            when {
                kind != RingKind.UNKNOWN -> arc(color, center, start, sweep, cap, radius, width)
                // Too short for an arc: a hollow dot, as the web app's hollow amber dot.
                sweep <= 2f * cap -> dot(color, center, start + sweep / 2f, radius, width * dotScale(sweep, cap) / 2f - hair / 2f, stroke = hair)
                else -> {
                    arc(color, center, start, sweep, cap, radius - width / 2f + hair / 2f, hair)
                    arc(color, center, start, sweep, cap, radius + width / 2f - hair / 2f, hair)
                }
            }
        }
    }

    /** A segment from [start] over [sweep] degrees whose round caps stay inside it. */
    private fun Canvas.arc(color: Color, center: Float, start: Float, sweep: Float, cap: Float, radius: Float, width: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color.toArgb()
            strokeWidth = width
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        if (sweep >= 359.9f) {
            drawCircle(center, center, radius, paint.apply { strokeCap = Paint.Cap.BUTT })
            return
        }
        val inner = sweep - 2f * cap
        if (inner > 0f) {
            drawArc(RectF(center - radius, center - radius, center + radius, center + radius), start + cap, inner, false, paint)
        } else {
            // Too short for its caps: a dot at the segment's middle, as wide as the segment allows.
            dot(color, center, start + sweep / 2f, radius, width * dotScale(sweep, cap) / 2f, stroke = null)
        }
    }

    /** A dot of [size] radius at [angle] on the ring: filled, or a circle of [stroke] width. */
    private fun Canvas.dot(color: Color, center: Float, angle: Float, radius: Float, size: Float, stroke: Float?) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color.toArgb()
            if (stroke == null) {
                style = Paint.Style.FILL
            } else {
                style = Paint.Style.STROKE
                strokeWidth = stroke
            }
        }
        val t = Math.toRadians(angle.toDouble())
        drawCircle(center + radius * cos(t).toFloat(), center + radius * sin(t).toFloat(), size, paint)
    }

    private fun dotScale(sweep: Float, cap: Float): Float = (sweep / (2f * cap)).coerceIn(0.35f, 1f)

    private fun degreesOf(length: Float, radius: Float): Float = (length / radius) * (180f / PI.toFloat())
}
