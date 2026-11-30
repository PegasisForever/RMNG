package dev.rmng.watch.wear.face

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The sources of the `watchface` module, read by the wear module's tests. Gradle runs the
 * tests from the wear module's directory, so the face module is `../watchface`.
 */
internal object FaceFiles {
    val module: File = File("../watchface").also {
        check(File(it, "build.gradle.kts").isFile) { "the watchface module is not at ${it.absolutePath}" }
    }
    val main = File(module, "src/main")
    val faceXml = File(main, "res/raw/watchface.xml")
    val infoXml = File(main, "res/xml/watch_face_info.xml")
    val strings = File(main, "res/values/strings.xml")
    val manifest = File(main, "AndroidManifest.xml")
    val buildScript = File(module, "build.gradle.kts")
    val preview = File(main, "res/drawable-nodpi/preview.png")

    /** The wear app's own manifest. */
    val wearManifest = File("src/main/AndroidManifest.xml")

    fun parse(file: File): Element =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file).documentElement

    /** The face's root `WatchFace` element. */
    fun face(): Element = parse(faceXml)

    /** The names of the face module's string resources. */
    fun stringNames(): Set<String> = parse(strings).children("string").map { it.getAttribute("name") }.toSet()
}

/** The direct child elements, optionally only those named [tag]. */
internal fun Element.children(tag: String? = null): List<Element> {
    val out = ArrayList<Element>()
    val nodes = childNodes
    for (i in 0 until nodes.length) {
        val n = nodes.item(i)
        if (n is Element && (tag == null || n.tagName == tag)) out += n
    }
    return out
}

/** Every descendant element named [tag], in document order. */
internal fun Element.descendants(tag: String): List<Element> {
    val list = getElementsByTagName(tag)
    return (0 until list.length).map { list.item(it) as Element }
}

/** An attribute's value, or null when it is absent. */
internal fun Element.attr(name: String): String? = if (hasAttribute(name)) getAttribute(name) else null
