package dev.rmng.watch.wear.ui

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.wear.R
import dev.rmng.watch.wear.ui.theme.RmngColors
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The drawables' color resources copy [RmngColors]: they must stay equal. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class PaletteResourcesTest {
    @Test fun colorResourcesMatchThePalette() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pairs: List<Pair<Int, Color>> = listOf(
            R.color.rmng_bg to RmngColors.Bg,
            R.color.rmng_surface to RmngColors.Surface,
            R.color.rmng_on_surface to RmngColors.OnSurface,
            R.color.rmng_on_surface_var to RmngColors.OnSurfaceVar,
            R.color.rmng_work to RmngColors.Work,
            R.color.rmng_idle to RmngColors.Idle,
            R.color.rmng_attn to RmngColors.Attn,
            R.color.rmng_attn_hi to RmngColors.AttnHi,
            R.color.rmng_claude to RmngColors.Claude,
        )
        for ((res, color) in pairs) {
            assertEquals(context.resources.getResourceEntryName(res), Integer.toHexString(color.toArgb()), Integer.toHexString(context.getColor(res)))
        }
    }
}
