package dev.rmng.watch.wear.complication

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ColorRamp
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationText
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.wear.MainActivity
import dev.rmng.watch.wear.R
import dev.rmng.watch.wear.core.FleetGroups
import dev.rmng.watch.wear.core.GlanceModel
import dev.rmng.watch.wear.ui.theme.RmngColors
import androidx.compose.ui.graphics.toArgb

/**
 * The fleet as a watch face complication. Short text: the attention count. Ranged value: the
 * working clones over the live ones (a blue arc on the face), with the attention count as its
 * text. Push only: the app requests an update when either changes.
 */
class AttentionComplicationService : SuspendingComplicationDataSourceService() {
    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? =
        build(request.complicationType, GlanceModel.of(SummaryCache(this).load()))

    override fun getPreviewData(type: ComplicationType): ComplicationData? =
        build(type, GlanceModel(true, attention = 2, working = 3, idle = 4, total = 9, titles = emptyList(), groups = FleetGroups(2, 3, 3, 1)), tap = false)

    private fun build(type: ComplicationType, g: GlanceModel, tap: Boolean = true): ComplicationData? {
        val value = if (g.hasData) g.attention.toString() else "?"
        val description = plain(if (g.hasData) "${g.attention} clones need you" else "RMNG has no data yet")
        val action = if (tap) openApp() else null
        return when (type) {
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(plain(value), description)
                .setTitle(plain(TITLE))
                .setMonochromaticImage(icon())
                .setTapAction(action)
                .build()
            ComplicationType.RANGED_VALUE -> {
                val max = maxOf(g.live, 1).toFloat()
                val working = g.groups.working.toFloat().coerceAtMost(max)
                RangedValueComplicationData.Builder(working, 0f, max, plain("${g.attention} need you, ${g.groups.working} of ${g.live} working"))
                    .setText(plain(value))
                    .setTitle(plain(TITLE))
                    .setMonochromaticImage(icon())
                    // `--work` to `--work-tx`: the working color of the fleet ring.
                    .setColorRamp(ColorRamp(intArrayOf(RmngColors.Work.toArgb(), RmngColors.WorkTx.toArgb()), true))
                    .setTapAction(action)
                    .build()
            }
            else -> null
        }
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun icon(): MonochromaticImage =
        MonochromaticImage.Builder(Icon.createWithResource(this, R.drawable.ic_tile)).build()

    private fun plain(s: String): ComplicationText = PlainComplicationText.Builder(s).build()

    private companion object {
        const val TITLE = "need"
    }
}
