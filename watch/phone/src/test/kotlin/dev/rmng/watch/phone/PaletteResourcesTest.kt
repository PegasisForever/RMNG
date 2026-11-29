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

/** The drawables' color resources copy [RmngColors]: they must stay equal. */
@RunWith(RobolectricTestRunner::class)
class PaletteResourcesTest {
    @Test fun colorResourcesMatchThePalette() {
        val context: Context = RuntimeEnvironment.getApplication()
        val pairs: List<Pair<Int, Color>> = listOf(
            R.color.rmng_surface to RmngColors.Surface,
            R.color.rmng_claude to RmngColors.Claude,
        )
        for ((res, color) in pairs) {
            assertEquals(context.resources.getResourceEntryName(res), Integer.toHexString(color.toArgb()), Integer.toHexString(context.getColor(res)))
        }
    }
}
