package dev.rmng.watch.wear.core

import kotlin.math.max
import kotlin.math.min

/**
 * Zoom and pan of an image fitted inside a view. [scale] 1 is the fitted size. The offsets
 * move the image center from the view center, in view pixels, and are kept so the image
 * edge never leaves the view edge.
 */
data class ZoomPan(val scale: Float = 1f, val offsetX: Float = 0f, val offsetY: Float = 0f) {

    fun zoomBy(factor: Float, box: Box): ZoomPan {
        val s = (scale * factor).coerceIn(MIN_SCALE, MAX_SCALE)
        // Keep the point at the view center fixed while zooming.
        val k = s / scale
        return ZoomPan(s, offsetX * k, offsetY * k).clamped(box)
    }

    /**
     * Zooms to [target] keeping the image point under ([px], [py]) where it is. The point is in
     * view pixels from the view center, as a tap gives it.
     */
    fun zoomAt(target: Float, px: Float, py: Float, box: Box): ZoomPan {
        val s = target.coerceIn(MIN_SCALE, MAX_SCALE)
        val k = s / scale
        return ZoomPan(s, px - (px - offsetX) * k, py - (py - offsetY) * k).clamped(box)
    }

    /** Double tap: back to the fitted view when zoomed in, else [DOUBLE_TAP_SCALE] at the tap point. */
    fun toggledAt(px: Float, py: Float, box: Box): ZoomPan =
        if (scale > MIN_SCALE + 0.05f) ZoomPan() else zoomAt(DOUBLE_TAP_SCALE, px, py, box)

    fun panBy(dx: Float, dy: Float, box: Box): ZoomPan = copy(offsetX = offsetX + dx, offsetY = offsetY + dy).clamped(box)

    fun clamped(box: Box): ZoomPan {
        val maxX = max(0f, (box.fittedWidth * scale - box.viewWidth) / 2f)
        val maxY = max(0f, (box.fittedHeight * scale - box.viewHeight) / 2f)
        return copy(offsetX = offsetX.coerceIn(-maxX, maxX), offsetY = offsetY.coerceIn(-maxY, maxY))
    }

    /** The image and view sizes, in pixels. */
    data class Box(val imageWidth: Float, val imageHeight: Float, val viewWidth: Float, val viewHeight: Float) {
        private val fit: Float get() =
            if (imageWidth <= 0f || imageHeight <= 0f) 1f else min(viewWidth / imageWidth, viewHeight / imageHeight)
        val fittedWidth: Float get() = imageWidth * fit
        val fittedHeight: Float get() = imageHeight * fit
    }

    companion object {
        const val MIN_SCALE = 1f
        const val MAX_SCALE = 6f
        const val DOUBLE_TAP_SCALE = 2f

        /**
         * How far past [MIN_SCALE] and [MAX_SCALE] the crown may stretch the zoom before it
         * springs back: a rubber band, a third of the extra turn.
         */
        fun stretched(raw: Float): Float = when {
            raw > MAX_SCALE -> MAX_SCALE + (raw - MAX_SCALE) / 3f
            raw < MIN_SCALE -> MIN_SCALE - (MIN_SCALE - raw) / 3f
            else -> raw
        }

        /** The zoom factor for a crown turn of [pixels] (positive zooms in). */
        fun crownFactor(pixels: Float): Float = (1f + pixels / 400f).coerceIn(0.5f, 2f)
    }
}
