package dev.rmng.watch.wear.face

import dev.rmng.watch.wear.DeepLink
import dev.rmng.watch.wear.complication.AttentionComplication
import dev.rmng.watch.wear.complication.AttentionComplicationService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import kotlin.math.hypot

/**
 * The watch face module's XML against the wear app it reads: the provider it names, the
 * component its taps launch, the package the app trusts, and the layout rules the
 * Watch Face Format reference sets.
 */
class WatchFaceDefinitionTest {
    private val face = FaceFiles.face()
    private val slots = face.descendants("ComplicationSlot")
    private fun slot(id: Int) = slots.single { it.getAttribute("slotId") == id.toString() }

    private val androidNs = "http://schemas.android.com/apk/res/android"

    /** The wear app's applicationId, which a component name on the watch starts with. */
    private val appId: String = Regex("""applicationId\s*=\s*"([^"]+)"""")
        .find(java.io.File("build.gradle.kts").readText())!!.groupValues[1]

    private val provider = "$appId/${AttentionComplicationService::class.java.name}"

    private fun Element.policy() = children("DefaultProviderPolicy").single()
    private fun Element.types() = getAttribute("supportedTypes").split(" ").toSet()

    @Test fun ringAndCountAreHiddenSlotsFedByTheRmngProvider() {
        val ring = slot(FaceSamples.RING)
        assertEquals("FALSE", ring.getAttribute("isCustomizable"))
        assertEquals(setOf("WEIGHTED_ELEMENTS", "RANGED_VALUE"), ring.types())
        with(ring.policy()) {
            assertEquals(provider, getAttribute("primaryProvider"))
            assertEquals("WEIGHTED_ELEMENTS", getAttribute("primaryProviderType"))
            assertEquals(provider, getAttribute("secondaryProvider"))
            assertEquals("RANGED_VALUE", getAttribute("secondaryProviderType"))
            assertEquals("WATCH_BATTERY", getAttribute("defaultSystemProvider"))
            assertEquals("RANGED_VALUE", getAttribute("defaultSystemProviderType"))
        }

        val count = slot(FaceSamples.COUNT)
        assertEquals("FALSE", count.getAttribute("isCustomizable"))
        assertEquals(provider, count.policy().getAttribute("primaryProvider"))
        assertEquals("SHORT_TEXT", count.policy().getAttribute("primaryProviderType"))
    }

    @Test fun everyPolicyTypeIsOneTheSlotDrawsAndTheProviderServes() {
        val served = AttentionComplication.TYPES.map { it.name }.toSet()
        assertTrue("at most 8 slots", slots.size <= 8)
        assertEquals(slots.size, slots.map { it.getAttribute("slotId") }.toSet().size)
        for (s in slots) {
            val id = s.getAttribute("slotId")
            val drawn = s.children("Complication").map { it.getAttribute("type") }.toSet()
            assertEquals("slot $id draws each supported type", s.types(), drawn)
            val p = s.policy()
            for ((who, type) in listOf("primary" to "primaryProviderType", "secondary" to "secondaryProviderType", "system" to "defaultSystemProviderType")) {
                val t = p.attr(type) ?: continue
                if (t != "EMPTY") assertTrue("slot $id $who type $t", t in s.types())
            }
            for (key in listOf("primaryProvider", "secondaryProvider")) {
                val component = p.attr(key) ?: continue
                assertEquals(provider, component)
                val t = p.getAttribute("${key}Type")
                assertTrue("RMNG serves $t", t in served)
            }
        }
    }

    @Test fun ringAndCountTapsLaunchTheAttentionAlias() {
        val target = "$appId/${DeepLink.ATTENTION_ALIAS}"
        val launches = face.descendants("Launch")
        assertTrue(launches.isNotEmpty())
        launches.forEach { assertEquals(target, it.getAttribute("target")) }
        // Both ring renderings and both count colors carry it.
        val ring = slot(FaceSamples.RING).children("Complication")
        assertEquals(2, ring.count { c -> c.descendants("Launch").isNotEmpty() })
        assertEquals(2, slot(FaceSamples.COUNT).descendants("Launch").size)

        // The alias exists in the wear app, exported, on MainActivity.
        val wearNamespace = "dev.rmng.watch.wear"
        val alias = FaceFiles.parse(FaceFiles.wearManifest).descendants("activity-alias")
            .single { wearNamespace + it.getAttributeNS(androidNs, "name") == DeepLink.ATTENTION_ALIAS }
        assertEquals("true", alias.getAttributeNS(androidNs, "exported"))
        assertEquals(".MainActivity", alias.getAttributeNS(androidNs, "targetActivity"))
    }

    @Test fun facePackageIsTheOneTheProviderTrustsAndPushAccepts() {
        val facePackage = Regex("""applicationId\s*=\s*"([^"]+)"""").find(FaceFiles.buildScript.readText())!!.groupValues[1]
        assertEquals("dev.rmng.watch.watchfacepush.fleet", facePackage)
        // Watch Face Push accepts only <app package>.watchfacepush.<name>.
        assertTrue(facePackage.startsWith("$appId.watchfacepush."))
        val safe = FaceFiles.parse(FaceFiles.wearManifest).descendants("meta-data")
            .single { it.getAttributeNS(androidNs, "name") == "android.support.wearable.complications.SAFE_WATCH_FACES" }
        assertEquals(facePackage, safe.getAttributeNS(androidNs, "value"))
    }

    @Test fun manifestIsAResourceOnlyFormat4Face() {
        val manifest = FaceFiles.parse(FaceFiles.manifest)
        // Watch Face Push rejects any other tag.
        val allowed = setOf("manifest", "uses-feature", "uses-sdk", "application", "property", "meta-data")
        val tags = manifest.getElementsByTagName("*").let { l -> (0 until l.length).map { (l.item(it) as Element).tagName } }
        assertTrue("tags $tags", tags.all { it in allowed })
        val app = manifest.children("application").single()
        assertEquals("false", app.getAttributeNS(androidNs, "hasCode"))
        val version = manifest.descendants("property").single { it.getAttributeNS(androidNs, "name") == "com.google.wear.watchface.format.version" }
        assertEquals("4", version.getAttributeNS(androidNs, "value"))
    }

    @Test fun slotsDoNotOverlapAndTheRingStaysInItsBand() {
        val ringSlot = slot(FaceSamples.RING)
        val band = ringSlot.children("BoundingArc").single()
        val outer = band.getAttribute("width").toDouble() / 2
        val inner = outer - band.getAttribute("thickness").toDouble()
        val c = band.getAttribute("centerX").toDouble()
        assertEquals(225.0, c, 0.0)

        // Every arc drawn in the ring slot lies inside the band, and 10 px or more inside the
        // face's edge (the burn-in margin of the always-on guide).
        for (arc in ringSlot.descendants("Arc")) {
            val r = arc.getAttribute("width").toDouble() / 2
            val half = (arc.children("Stroke") + arc.children("WeightedStroke")).maxOf { it.getAttribute("thickness").toDouble() } / 2
            assertTrue("arc at $r is inside $inner..$outer", r - half >= inner && r + half <= outer)
            assertTrue(r + half <= 225 - 10)
        }

        // The other slots: their bounds, in face coordinates.
        val boxes = slots.filter { it !== ringSlot }.map { s ->
            val b = s.children().single { it.tagName.startsWith("Bounding") }
            check(b.tagName != "BoundingArc")
            val x = s.getAttribute("x").toDouble() + b.getAttribute("x").toDouble()
            val y = s.getAttribute("y").toDouble() + b.getAttribute("y").toDouble()
            Box(s.getAttribute("slotId"), b.tagName, x, y, x + b.getAttribute("width").toDouble(), y + b.getAttribute("height").toDouble())
        }
        for (b in boxes) assertTrue("slot ${b.id} reaches ${b.reach()}, inside the ring's band at $inner", b.reach() < inner)
        for (i in boxes.indices) for (j in i + 1 until boxes.size) {
            assertFalse("slots ${boxes[i].id} and ${boxes[j].id} overlap", boxes[i].overlaps(boxes[j]))
        }
    }

    @Test fun everyNameTheFaceShowsIsAString() {
        val strings = FaceFiles.stringNames()
        val names = (face.descendants("ColorConfiguration") + face.descendants("ColorOption") + slots)
            .mapNotNull { it.attr("displayName") }
        assertTrue(names.isNotEmpty())
        names.forEach { assertTrue("no string $it", it in strings) }
        val label = FaceFiles.parse(FaceFiles.manifest).children("application").single().getAttributeNS(androidNs, "label")
        assertTrue(label.removePrefix("@string/") in strings)
        // Every customizable slot has a name in the editor.
        slots.filter { it.attr("isCustomizable") != "FALSE" }.forEach { assertTrue(it.hasAttribute("displayName")) }

        val accent = face.descendants("ColorConfiguration").single()
        assertTrue(accent.getAttribute("defaultValue") in accent.children("ColorOption").map { it.getAttribute("id") })
    }

    @Test fun watchFaceInfoNamesThePreview() {
        val info = FaceFiles.parse(FaceFiles.infoXml)
        assertEquals("@drawable/preview", info.children("Preview").single().getAttribute("value"))
        assertTrue(FaceFiles.preview.isFile)
        assertEquals("true", info.children("Editable").single().getAttribute("value"))
    }

    private data class Box(val id: String, val shape: String, val left: Double, val top: Double, val right: Double, val bottom: Double) {
        /** The farthest point from the face's center: a box's corner, or an oval's edge. */
        fun reach(): Double = if (shape == "BoundingOval") {
            hypot((left + right) / 2 - 225, (top + bottom) / 2 - 225) + (right - left) / 2
        } else {
            listOf(left, right).maxOf { x -> listOf(top, bottom).maxOf { y -> hypot(x - 225, y - 225) } }
        }

        fun overlaps(o: Box) = left < o.right && o.left < right && top < o.bottom && o.top < bottom
    }
}
