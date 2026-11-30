package dev.rmng.watch.phone

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import dev.rmng.watch.phone.ui.RmngColors
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** The color resources of the drawables and the widget preview copy [RmngColors]: they must stay equal. */
@RunWith(RobolectricTestRunner::class)
class PaletteResourcesTest {
    @Test fun colorResourcesMatchThePalette() {
        val context: Context = RuntimeEnvironment.getApplication()
        val pairs: List<Pair<Int, Color>> = listOf(
            R.color.rmng_surface to RmngColors.Surface,
            R.color.rmng_claude to RmngColors.Claude,
            R.color.rmng_surface_low to RmngColors.SurfaceLow,
            R.color.rmng_track to RmngColors.Track,
            R.color.rmng_work to RmngColors.Work,
            R.color.rmng_idle to RmngColors.Idle,
            R.color.rmng_wait to RmngColors.Wait,
            R.color.rmng_off to RmngColors.Off,
            R.color.rmng_attn to RmngColors.Attn,
            R.color.rmng_attn_hi to RmngColors.AttnHi,
            R.color.rmng_attn_tx to RmngColors.AttnTx,
        )
        for ((res, color) in pairs) {
            assertEquals(context.resources.getResourceEntryName(res), Integer.toHexString(color.toArgb()), Integer.toHexString(context.getColor(res)))
        }
    }
}
