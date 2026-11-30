package dev.rmng.watch.wear.complication

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationText
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.data.WeightedElementsComplicationData
import androidx.wear.watchface.complications.data.WeightedElementsComplicationData.Element
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceService
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.DeepLink
import dev.rmng.watch.wear.MainActivity
import dev.rmng.watch.wear.core.Fixtures
import dev.rmng.watch.wear.core.GlanceModel
import dev.rmng.watch.wear.ui.theme.RmngColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * The complication data built for each summary. The fixture's groups: pega-we-150 and
 * pega-we-131 need the operator, 2 clones work, 3 are idle, none is offline, so 7 are live.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class AttentionComplicationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val summary = Fixtures.summary()
    private val fleet = GlanceModel.of(summary)

    /** Nobody needs the operator: pega-we-150 counts as idle, pega-we-131 as offline. */
    private val calm = GlanceModel.of(summary.copy(attention = emptyList()))

    /** A summary with no clones. */
    private val noClones = GlanceModel.of(WatchSummary())

    /** Built and checked the way the data source service checks each reply. */
    @Suppress("RestrictedApi")
    private fun build(type: ComplicationType, g: GlanceModel): ComplicationData =
        checkNotNull(AttentionComplication.data(context, type, g)) { "no $type data" }.also { it.validate() }

    private inline fun <reified T : ComplicationData> built(type: ComplicationType, g: GlanceModel): T = build(type, g) as T

    private fun ComplicationText?.read(): String = checkNotNull(this).getTextAt(context.resources, Instant.EPOCH).toString()

    @Test fun shortTextIsTheCount() {
        val d = built<ShortTextComplicationData>(ComplicationType.SHORT_TEXT, fleet)
        assertEquals("2", d.text.read())
        assertEquals("need", d.title.read())
        assertEquals("2 clones need you", d.contentDescription.read())
        assertNotNull(d.monochromaticImage)
    }

    @Test fun rangedValueIsWorkingOverLive() {
        val d = built<RangedValueComplicationData>(ComplicationType.RANGED_VALUE, fleet)
        assertEquals(2f, d.value)
        assertEquals(0f, d.min)
        assertEquals(7f, d.max)
        assertEquals("2", d.text.read())
        assertEquals("2 clones need you, 2 of 7 working", d.contentDescription.read())
        assertEquals(listOf(RmngColors.Work.toArgb(), RmngColors.WorkTx.toArgb()), d.colorRamp!!.colors.toList())
    }

    @Test fun weightedElementsAreTheFleetRingInTheTilesOrderAndColors() {
        val d = built<WeightedElementsComplicationData>(ComplicationType.WEIGHTED_ELEMENTS, fleet)
        // No offline segment: an element's weight must be over 0.
        assertEquals(
            listOf(Element(2f, RmngColors.Attn.toArgb()), Element(2f, RmngColors.Work.toArgb()), Element(3f, RmngColors.Idle.toArgb())),
            d.elements,
        )
        assertEquals("2", d.text.read())
        assertEquals("need", d.title.read())
        assertEquals("2 clones need you, 2 working, 3 idle", d.contentDescription.read())
        assertNotNull(d.monochromaticImage)

        val quiet = built<WeightedElementsComplicationData>(ComplicationType.WEIGHTED_ELEMENTS, calm)
        assertEquals(
            listOf(Element(2f, RmngColors.Work.toArgb()), Element(4f, RmngColors.Idle.toArgb()), Element(1f, RmngColors.Off.toArgb())),
            quiet.elements,
        )
        assertEquals("No clones need you, 2 working, 4 idle, 1 offline", quiet.contentDescription.read())
    }

    @Test fun weightedTextsFitSevenCharactersAndTheRingFitsTheElementLimit() {
        val many = GlanceModel.of(summary.copy(attention = summary.clones.map { it.id }))
        for (g in listOf(fleet, calm, noClones, GlanceModel.EMPTY, many, AttentionComplication.PREVIEW)) {
            val d = built<WeightedElementsComplicationData>(ComplicationType.WEIGHTED_ELEMENTS, g)
            assertTrue(d.text.read().length <= 7)
            assertTrue(d.title.read().length <= 7)
            assertTrue(d.elements.size in 1..WeightedElementsComplicationData.getMaxElements())
        }
    }

    /** An empty element list would mark the data as a placeholder: the tile's grey ring instead. */
    @Test fun withNoDataOrNoClonesTheRingIsOneGreySegment() {
        val grey = listOf(Element(1f, RmngColors.Surface.toArgb()))
        assertEquals(grey, built<WeightedElementsComplicationData>(ComplicationType.WEIGHTED_ELEMENTS, GlanceModel.EMPTY).elements)
        val none = built<WeightedElementsComplicationData>(ComplicationType.WEIGHTED_ELEMENTS, noClones)
        assertEquals(grey, none.elements)
        assertEquals("0", none.text.read())
    }

    @Test fun longTextNamesTheFirstCloneThatNeedsYou() {
        val d = built<LongTextComplicationData>(ComplicationType.LONG_TEXT, fleet)
        assertEquals("Add retry to the invoice webhook", d.text.read())
        assertEquals("2 need you", d.title.read())
        assertEquals("Add retry to the invoice webhook and 1 more clone need you", d.contentDescription.read())
        assertNotNull(d.monochromaticImage)

        val one = built<LongTextComplicationData>(ComplicationType.LONG_TEXT, GlanceModel.of(summary.copy(attention = listOf("pega-we-150"))))
        assertEquals("1 needs you", one.title.read())
        assertEquals("Add retry to the invoice webhook needs you", one.contentDescription.read())

        val three = GlanceModel.of(summary.copy(attention = summary.attention + "pega-we-120"))
        assertEquals(
            "Add retry to the invoice webhook and 2 more clones need you",
            built<LongTextComplicationData>(ComplicationType.LONG_TEXT, three).contentDescription.read(),
        )
    }

    @Test fun longTextWhenNothingNeedsYouGivesTheCounts() {
        val d = built<LongTextComplicationData>(ComplicationType.LONG_TEXT, calm)
        assertEquals("Nothing needs you", d.text.read())
        assertEquals("2 working · 4 idle · 1 offline", d.title.read())
        assertEquals("No clones need you, 2 working, 4 idle, 1 offline", d.contentDescription.read())
    }

    @Test fun beforeTheFirstSummaryEveryTypeSaysSo() {
        for (type in AttentionComplication.TYPES) {
            assertEquals(type.name, "RMNG has no data yet", build(type, GlanceModel.EMPTY).spoken(type))
        }
        assertEquals("?", built<ShortTextComplicationData>(ComplicationType.SHORT_TEXT, GlanceModel.EMPTY).text.read())
        assertEquals("?", built<RangedValueComplicationData>(ComplicationType.RANGED_VALUE, GlanceModel.EMPTY).text.read())
        assertEquals("?", built<WeightedElementsComplicationData>(ComplicationType.WEIGHTED_ELEMENTS, GlanceModel.EMPTY).text.read())
        val long = built<LongTextComplicationData>(ComplicationType.LONG_TEXT, GlanceModel.EMPTY)
        assertEquals("No data yet", long.text.read())
        assertEquals("RMNG", long.title.read())
    }

    @Test fun everyTypeHasAContentDescription() {
        for (g in listOf(fleet, calm, noClones, GlanceModel.EMPTY)) {
            for (type in AttentionComplication.TYPES) {
                assertTrue("$type $g", build(type, g).spoken(type).isNotBlank())
            }
        }
    }

    /** The complication counts what the tile counts: an attention id missing from the clone list is not counted. */
    @Test fun theCountIsTheTiles() {
        val g = GlanceModel.of(summary.copy(attention = summary.attention + "gone"))
        assertEquals(3, g.attention)
        assertEquals("2", built<ShortTextComplicationData>(ComplicationType.SHORT_TEXT, g).text.read())
    }

    @Test fun aTapOpensTheFirstCloneThatNeedsYouAndItsWaitingSession() {
        for (type in AttentionComplication.TYPES) {
            val pending = checkNotNull(build(type, fleet).tapAction) { "$type has no tap" }
            val shadow = shadowOf(pending)
            assertTrue(shadow.isActivity)
            assertTrue(shadow.isImmutable)
            assertEquals(AttentionComplication.TAP_REQUEST, shadow.requestCode)
            val intent = shadow.savedIntent
            assertEquals(DeepLink.ACTION_OPEN_CLONE, intent.action)
            assertEquals(ComponentName(context, MainActivity::class.java), intent.component)
            assertEquals(DeepLink.Target.Clone("pega-we-150", openWaiting = true), DeepLink.target(intent))
        }
        // pega-we-131 has no session counts, so its tap opens only the clone.
        val offline = GlanceModel.of(summary.copy(attention = listOf("pega-we-131")))
        val intent = shadowOf(build(ComplicationType.SHORT_TEXT, offline).tapAction!!).savedIntent
        assertEquals(DeepLink.Target.Clone("pega-we-131", openWaiting = false), DeepLink.target(intent))
    }

    @Test fun aTapOpensTheAttentionFormWhenNothingNeedsYou() {
        for (g in listOf(calm, GlanceModel.EMPTY)) {
            for (type in AttentionComplication.TYPES) {
                val intent = shadowOf(build(type, g).tapAction!!).savedIntent
                assertEquals(DeepLink.ACTION_OPEN_ATTENTION, intent.action)
                assertEquals(DeepLink.Target.Attention, DeepLink.target(intent))
            }
        }
    }

    @Test fun otherTypesGetNothing() {
        for (type in ComplicationType.entries - AttentionComplication.TYPES.toSet()) {
            assertNull(type.name, AttentionComplication.data(context, type, fleet))
        }
    }

    @Test fun theManifestListsTheTypesAndTrustsTheRmngFace() {
        val info = context.packageManager.getServiceInfo(
            ComponentName(context, AttentionComplicationService::class.java),
            PackageManager.GET_META_DATA,
        )
        val meta = info.metaData
        assertEquals(
            AttentionComplication.TYPES.joinToString(",") { it.name },
            meta.getString(ComplicationDataSourceService.METADATA_KEY_SUPPORTED_TYPES),
        )
        assertEquals("dev.rmng.watch.watchfacepush.fleet", meta.getString(ComplicationDataSourceService.METADATA_KEY_SAFE_WATCH_FACES))
    }

    @Test fun previewDataServesEveryTypeWithNoTap() {
        val service = Robolectric.buildService(AttentionComplicationService::class.java).create().get()
        for (type in AttentionComplication.TYPES) {
            val d = checkNotNull(service.getPreviewData(type)) { "no $type preview" }
            assertNull(d.tapAction)
        }
        val ring = service.getPreviewData(ComplicationType.WEIGHTED_ELEMENTS) as WeightedElementsComplicationData
        assertEquals(listOf(2f, 3f, 3f, 1f), ring.elements.map { it.weight })
    }

    private fun ComplicationData.spoken(type: ComplicationType): String = when (this) {
        is ShortTextComplicationData -> contentDescription.read()
        is RangedValueComplicationData -> contentDescription.read()
        is WeightedElementsComplicationData -> contentDescription.read()
        is LongTextComplicationData -> contentDescription.read()
        else -> error("unexpected $type data")
    }
}
