package dev.rmng.watch.wear.face

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.icu.text.DateTimePatternGenerator
import android.icu.text.SimpleDateFormat
import androidx.core.content.res.ResourcesCompat
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationText
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.data.WeightedElementsComplicationData
import dev.rmng.watch.wear.R
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Date
import java.util.Locale

/** A complication's monochromatic image, drawn in [color] inside [bounds]. */
internal fun interface FaceIcon {
    fun draw(canvas: Canvas, bounds: RectF, color: Int)
}

/** What a complication slot holds: its type and the `COMPLICATION.*` fields the face reads. */
internal data class SlotData(val type: String, val fields: Map<String, Any>, val icon: FaceIcon? = null) {
    companion object {
        /** The fields the Watch Face Format runtime exposes for [data]. */
        fun of(context: Context, data: ComplicationData, icon: FaceIcon? = null): SlotData {
            fun ComplicationText?.read(): String = this?.getTextAt(context.resources, Instant.EPOCH)?.toString().orEmpty()
            return when (data) {
                is ShortTextComplicationData ->
                    SlotData("SHORT_TEXT", mapOf("TEXT" to data.text.read(), "TITLE" to data.title.read()), icon)
                is LongTextComplicationData ->
                    SlotData("LONG_TEXT", mapOf("TEXT" to data.text.read(), "TITLE" to data.title.read()), icon)
                is RangedValueComplicationData -> SlotData(
                    "RANGED_VALUE",
                    mapOf(
                        "RANGED_VALUE_VALUE" to data.value.toDouble(),
                        "RANGED_VALUE_MIN" to data.min.toDouble(),
                        "RANGED_VALUE_MAX" to data.max.toDouble(),
                        "TEXT" to data.text.read(),
                        "TITLE" to data.title.read(),
                    ),
                    icon,
                )
                is WeightedElementsComplicationData -> SlotData(
                    "WEIGHTED_ELEMENTS",
                    mapOf(
                        "WEIGHTED_ELEMENTS_COLORS" to data.elements.joinToString(" ") { "#%08X".format(it.color) },
                        "WEIGHTED_ELEMENTS_WEIGHTS" to data.elements.joinToString(" ") { it.weight.toString() },
                        "WEIGHTED_ELEMENTS_BACKGROUND_COLOR" to "#%08X".format(data.elementBackgroundColor),
                        "TEXT" to data.text.read(),
                        "TITLE" to data.title.read(),
                    ),
                    icon,
                )
                else -> error("no face fields for ${data.type}")
            }
        }
    }
}

/** One frame of the face: the mode, the clock, the user's accent option and each slot's data. */
internal data class FaceFrame(
    val ambient: Boolean = false,
    val time: LocalDateTime = LocalDateTime.of(2026, 11, 30, 10, 8, 32),
    val is24Hour: Boolean = false,
    /** A ColorOption id of the accent setting. Null is the face's default. */
    val accent: String? = null,
    /** Slot id to data. A slot with no entry is empty. */
    val slots: Map<Int, SlotData> = emptyMap(),
)

/**
 * Draws `watchface.xml` the way its Watch Face Format reference pages describe, for the
 * elements the RMNG face uses. It reads the face's own XML, so the preview image and the
 * screenshot tests show the shipped face, not a copy of it.
 *
 * The rules it applies:
 * - The scene draws in document order, later elements on top, clipped to the face's circle.
 * - In ambient mode each Variant's value replaces its target attribute. Transitions are not
 *   drawn: a frame is either mode at rest.
 * - Angles start at 12 o'clock and run clockwise. An Arc's width and height are its stroke's
 *   center line, and a WeightedStroke puts `discreteGap` degrees between its elements.
 * - A complication slot draws the Complication whose type matches its data, clipped to its
 *   bounding shape. A BoundingArc is the band from its oval inward by its thickness, as the
 *   published faces that use it draw.
 * - Text sits centered on its box's height. SYNC_TO_DEVICE is Roboto Flex, the watch's system
 *   face, at the weight the Font names. An Outline strokes the glyphs, then the fill covers
 *   the inner half.
 * - Gyro, Launch and ScreenReader draw nothing.
 *
 * An element, attribute value, source or function outside that set throws.
 */
internal class FaceRenderer(private val context: Context, private val face: Element = FaceFiles.face()) {
    private val width = face.getAttribute("width").toFloat()
    private val height = face.getAttribute("height").toFloat()
    private val scene = face.children("Scene").single()
    private val flex: Typeface = checkNotNull(ResourcesCompat.getFont(context, R.font.roboto_flex))

    /** Each ColorConfiguration: its default option and each option's colors. */
    private val colorConfigs: Map<String, Pair<String, Map<String, List<String>>>> =
        face.children("UserConfigurations").flatMap { it.children() }.associate { c ->
            check(c.tagName == "ColorConfiguration") { "unsupported configuration <${c.tagName}>" }
            c.getAttribute("id") to (c.getAttribute("defaultValue") to c.children("ColorOption").associate { o ->
                o.getAttribute("id") to o.getAttribute("colors").trim().split(Regex("\\s+"))
            })
        }

    fun render(frame: FaceFrame, sizePx: Int = width.toInt()): Bitmap {
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(sizePx / width, sizePx / height)
        check(face.attr("clipShape") == "CIRCLE") { "only a round face is drawn" }
        canvas.clipPath(Path().apply { addOval(RectF(0f, 0f, width, height), Path.Direction.CW) })
        Pass(frame, canvas).run()
        return bitmap
    }

    private inner class Pass(private val frame: FaceFrame, private val canvas: Canvas) {
        private var slot: SlotData? = null
        private val expr = FaceExpr(::source, mapOf("clamp" to ::clamp, "icuBestText" to ::icuBestText))
        private val config: Map<String, String> = colorConfigs.flatMap { (id, cfg) ->
            val option = frame.accent?.takeIf { id == "accent" } ?: cfg.first
            val colors = checkNotNull(cfg.second[option]) { "no option $option in $id" }
            colors.mapIndexed { i, c -> "CONFIGURATION.$id.$i" to c }
        }.toMap()

        fun run() {
            canvas.drawColor(color(scene.attr("backgroundColor") ?: "#FF000000"))
            scene.children().forEach(::node)
        }

        private fun source(name: String): Any {
            if (name.startsWith("COMPLICATION.")) {
                val s = checkNotNull(slot) { "$name outside a complication" }
                return checkNotNull(s.fields[name.removePrefix("COMPLICATION.")]) { "the ${s.type} data has no $name" }
            }
            if (name.startsWith("CONFIGURATION.")) return checkNotNull(config[name]) { "no $name" }
            val t = frame.time
            return when (name) {
                "HOUR_1_12" -> ((t.hour + 11) % 12 + 1).toDouble()
                "HOUR_0_23" -> t.hour.toDouble()
                "HOUR_0_23_Z" -> "%02d".format(t.hour)
                "MINUTE" -> t.minute.toDouble()
                "MINUTE_Z" -> "%02d".format(t.minute)
                "IS_24_HOUR_MODE" -> frame.is24Hour
                else -> error("unsupported source [$name]")
            }
        }

        private fun clamp(a: List<Any>): Any =
            FaceExpr.num(a[0]).coerceIn(FaceExpr.num(a[1]), FaceExpr.num(a[2]))

        private fun icuBestText(a: List<Any>): Any {
            val pattern = DateTimePatternGenerator.getInstance(Locale.US).getBestPattern(a.single() as String)
            val format = SimpleDateFormat(pattern, Locale.US).apply { timeZone = android.icu.util.TimeZone.getTimeZone("UTC") }
            return format.format(Date.from(frame.time.toInstant(ZoneOffset.UTC)))
        }

        private fun node(el: Element) {
            when (el.tagName) {
                "Group" -> part(el) { el.children().forEach(::node) }
                "PartDraw" -> part(el) { el.children().forEach(::shape) }
                "PartText" -> part(el) { text(el) }
                "PartImage" -> part(el) { image(el) }
                "ComplicationSlot" -> slot(el)
                "Condition" -> condition(el)
                in SILENT -> Unit
                else -> error("unsupported element <${el.tagName}>")
            }
        }

        /** The attribute, or its ambient Variant's value in ambient mode. */
        private fun value(el: Element, name: String): String? {
            if (frame.ambient) {
                el.children("Variant").firstOrNull { it.getAttribute("mode") == "AMBIENT" && it.getAttribute("target") == name }
                    ?.let { return it.getAttribute("value") }
            }
            return el.attr(name)
        }

        /** A shape attribute, or the value of the Transform that targets it. */
        private fun shapeValue(el: Element, name: String): Float {
            val t = el.children("Transform").firstOrNull { it.getAttribute("target") == name }
            if (t != null) {
                check((t.attr("mode") ?: "TO") == "TO") { "only Transform mode TO is drawn" }
                return expr.number(t.getAttribute("value")).toFloat()
            }
            return expr.number(checkNotNull(el.attr(name)) { "<${el.tagName}> needs $name" }).toFloat()
        }

        private fun number(el: Element, name: String, default: Float): Float =
            value(el, name)?.let { expr.number(it).toFloat() } ?: default

        private fun color(text: String): Int = Color.parseColor(if (text.startsWith("#")) text else FaceExpr.text(expr.eval(text)))

        private fun list(text: String): List<String> =
            (if (text.startsWith("[")) FaceExpr.text(expr.eval(text)) else text).trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

        /**
         * Moves to the element's x and y, turns it by its angle about its pivot, applies its
         * alpha, and draws [body] unless it is invisible.
         */
        private inline fun part(el: Element, body: () -> Unit) {
            check(value(el, "scaleX") == null && value(el, "scaleY") == null) { "scaled <${el.tagName}> is not drawn" }
            val alpha = number(el, "alpha", 255f).coerceIn(0f, 255f)
            if (alpha == 0f) return
            val saved = canvas.save()
            canvas.translate(number(el, "x", 0f), number(el, "y", 0f))
            val angle = number(el, "angle", 0f)
            if (angle != 0f) {
                canvas.rotate(angle, number(el, "pivotX", 0.5f) * number(el, "width", 0f), number(el, "pivotY", 0.5f) * number(el, "height", 0f))
            }
            if (alpha < 255f) canvas.saveLayerAlpha(null, alpha.toInt())
            body()
            canvas.restoreToCount(saved)
        }

        private fun slot(el: Element) {
            val id = el.getAttribute("slotId").toInt()
            val data = frame.slots[id] ?: return
            check(data.type in el.getAttribute("supportedTypes").split(" ")) { "slot $id does not support ${data.type}" }
            val complication = checkNotNull(el.children("Complication").firstOrNull { it.getAttribute("type") == data.type }) {
                "slot $id has no Complication for ${data.type}"
            }
            part(el) {
                clip(el.children().single { it.tagName.startsWith("Bounding") })
                slot = data
                complication.children().forEach(::node)
                slot = null
            }
        }

        private fun clip(b: Element) {
            fun f(name: String) = b.getAttribute(name).toFloat()
            when (b.tagName) {
                "BoundingBox" -> canvas.clipRect(f("x"), f("y"), f("x") + f("width"), f("y") + f("height"))
                "BoundingRoundBox" -> canvas.clipPath(Path().apply {
                    addRoundRect(RectF(f("x"), f("y"), f("x") + f("width"), f("y") + f("height")), f("cornerRadius"), f("cornerRadius"), Path.Direction.CW)
                })
                "BoundingOval" -> canvas.clipPath(Path().apply {
                    addOval(RectF(f("x"), f("y"), f("x") + f("width"), f("y") + f("height")), Path.Direction.CW)
                })
                "BoundingArc" -> {
                    check(f("endAngle") - f("startAngle") >= 359f) { "only a full BoundingArc is drawn" }
                    val cx = f("centerX")
                    val cy = f("centerY")
                    val rx = f("width") / 2
                    val ry = f("height") / 2
                    val t = f("thickness")
                    canvas.clipPath(Path().apply {
                        fillType = Path.FillType.EVEN_ODD
                        addOval(RectF(cx - rx, cy - ry, cx + rx, cy + ry), Path.Direction.CW)
                        addOval(RectF(cx - rx + t, cy - ry + t, cx + rx - t, cy + ry - t), Path.Direction.CW)
                    })
                }
                else -> error("unsupported bounding shape <${b.tagName}>")
            }
        }

        private fun condition(el: Element) {
            val named = el.children("Expressions").single().children("Expression")
                .associate { it.getAttribute("name") to it.textContent.trim() }
            val pick = el.children("Compare").firstOrNull { expr.bool(named.getValue(it.getAttribute("expression"))) }
                ?: el.children("Default").firstOrNull()
                ?: return
            pick.children().forEach(::node)
        }

        private fun shape(el: Element) {
            when (el.tagName) {
                "Arc" -> arc(el)
                "Ellipse" -> {
                    val r = RectF(shapeValue(el, "x"), shapeValue(el, "y"), 0f, 0f).also {
                        it.right = it.left + shapeValue(el, "width")
                        it.bottom = it.top + shapeValue(el, "height")
                    }
                    el.children("Fill").forEach { canvas.drawOval(r, fillPaint(color(it.getAttribute("color")))) }
                    el.children("Stroke").forEach { canvas.drawOval(r, strokePaint(it)) }
                }
                in SILENT -> Unit
                else -> error("unsupported shape <${el.tagName}>")
            }
        }

        private fun arc(el: Element) {
            check((el.attr("direction") ?: "CLOCKWISE") == "CLOCKWISE") { "only clockwise arcs are drawn" }
            val cx = shapeValue(el, "centerX")
            val cy = shapeValue(el, "centerY")
            val w = shapeValue(el, "width")
            val h = shapeValue(el, "height")
            val oval = RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
            val start = shapeValue(el, "startAngle")
            val end = shapeValue(el, "endAngle")
            el.children("Stroke").forEach { sweep(oval, start, end - start, strokePaint(it)) }
            el.children("WeightedStroke").forEach { ws ->
                check(ws.attr("interpolate") != "true") { "interpolated weighted strokes are not drawn" }
                val colors = list(ws.getAttribute("colors")).map(::color)
                val weights = list(ws.attr("weights") ?: "").map { it.toFloat() }
                check(colors.size == weights.size) { "${colors.size} colors for ${weights.size} weights" }
                val total = weights.sum()
                if (total <= 0f) return@forEach
                val gap = ws.attr("discreteGap")?.toFloat() ?: 0f
                val usable = (end - start) - gap * (weights.size - 1)
                val paint = strokePaint(ws)
                var a = start
                weights.forEachIndexed { i, weight ->
                    val s = usable * weight / total
                    paint.color = colors[i]
                    sweep(oval, a, s, paint)
                    a += s + gap
                }
            }
        }

        private fun sweep(oval: RectF, start: Float, sweep: Float, paint: Paint) {
            if (sweep <= 0f) return
            canvas.drawArc(oval, start - 90f, sweep.coerceAtMost(360f), false, paint)
        }

        private fun strokePaint(stroke: Element) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            stroke.attr("color")?.let { color = color(it) }
            strokeWidth = stroke.getAttribute("thickness").toFloat()
            strokeCap = when (stroke.attr("cap") ?: "BUTT") {
                "ROUND" -> Paint.Cap.ROUND
                "SQUARE" -> Paint.Cap.SQUARE
                else -> Paint.Cap.BUTT
            }
        }

        private fun fillPaint(c: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = c }

        private fun text(part: Element) {
            val t = checkNotNull(part.children("Text").singleOrNull()) { "a PartText needs one Text" }
            val boxW = number(part, "width", 0f)
            val boxH = number(part, "height", 0f)
            val font = t.children("Font").single()
            check(font.getAttribute("family") == "SYNC_TO_DEVICE") { "only the device font is drawn" }
            val outline = font.children("Outline").singleOrNull()
            var s = content(outline ?: font)
            val paint = fillPaint(color(font.attr("color") ?: "#FFFFFFFF")).apply {
                typeface = flex
                textSize = font.getAttribute("size").toFloat()
                fontVariationSettings = "'wght' ${WEIGHTS.getValue(font.attr("weight") ?: "NORMAL")}, 'wdth' 100"
            }
            if (t.attr("ellipsis") == "TRUE" && paint.measureText(s) > boxW) {
                while (s.isNotEmpty() && paint.measureText("$s…") > boxW) s = s.dropLast(1)
                s = "${s.trimEnd()}…"
            }
            val tw = paint.measureText(s)
            val x = when (t.attr("align") ?: "START") {
                "CENTER" -> (boxW - tw) / 2
                "END" -> boxW - tw
                else -> 0f
            }
            val fm = paint.fontMetrics
            val baseline = (boxH - (fm.descent - fm.ascent)) / 2 - fm.ascent
            if (outline != null) {
                val stroke = Paint(paint).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = outline.getAttribute("width").toFloat()
                    strokeJoin = Paint.Join.ROUND
                    color = color(outline.getAttribute("color"))
                }
                canvas.drawText(s, x, baseline, stroke)
            }
            canvas.drawText(s, x, baseline, paint)
        }

        /** A Font's or a decoration's text: literal text and Templates. */
        private fun content(el: Element): String {
            val sb = StringBuilder()
            val nodes = el.childNodes
            for (i in 0 until nodes.length) {
                val n = nodes.item(i)
                when {
                    n.nodeType == Node.TEXT_NODE || n.nodeType == Node.CDATA_SECTION_NODE -> sb.append(n.nodeValue)
                    n is Element && n.tagName == "Template" -> sb.append(template(n))
                    n is Element && n.tagName == "Outline" -> Unit
                    n is Element -> error("unsupported text element <${n.tagName}>")
                }
            }
            return sb.toString().trim()
        }

        private fun template(el: Element): String {
            val format = StringBuilder()
            val args = ArrayList<String>()
            val nodes = el.childNodes
            for (i in 0 until nodes.length) {
                val n = nodes.item(i)
                when {
                    n.nodeType == Node.TEXT_NODE || n.nodeType == Node.CDATA_SECTION_NODE -> format.append(n.nodeValue)
                    n is Element && n.tagName == "Parameter" -> args += FaceExpr.text(expr.eval(n.getAttribute("expression")))
                    n is Element -> error("unsupported template element <${n.tagName}>")
                }
            }
            val f = format.toString().trim()
            check(f.replace("%s", "").none { it == '%' }) { "only %s is drawn in a Template: $f" }
            return String.format(Locale.US, f, *args.toTypedArray())
        }

        private fun image(part: Element) {
            val img = part.children("Image").single()
            check(img.getAttribute("resource") == "[COMPLICATION.MONOCHROMATIC_IMAGE]") { "only complication icons are drawn" }
            val icon = slot?.icon ?: return
            val tint = value(part, "tintColor")?.let(::color) ?: Color.WHITE
            icon.draw(canvas, RectF(0f, 0f, number(part, "width", 0f), number(part, "height", 0f)), tint)
        }
    }

    private companion object {
        /** Elements that draw nothing. */
        val SILENT = setOf("Variant", "Gyro", "Launch", "ScreenReader", "Transform")

        /** Font weights as `wght` values. */
        val WEIGHTS = mapOf(
            "THIN" to 100, "ULTRA_LIGHT" to 200, "EXTRA_LIGHT" to 200, "LIGHT" to 300, "NORMAL" to 400,
            "MEDIUM" to 500, "SEMI_BOLD" to 600, "BOLD" to 700, "ULTRA_BOLD" to 800, "EXTRA_BOLD" to 800,
            "BLACK" to 900, "EXTRA_BLACK" to 950,
        )
    }
}
