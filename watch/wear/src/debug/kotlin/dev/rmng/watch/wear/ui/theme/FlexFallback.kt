package dev.rmng.watch.wear.ui.theme

import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import dev.rmng.watch.wear.R

/**
 * Debug builds only: a bundled Roboto Flex for when the system has none. Robolectric, which
 * renders the screenshot tests, ships no Roboto Flex, so without this copy the screenshots would
 * show plain Roboto. On a watch the system font resolves first and this file is never read.
 *
 * `res/font/roboto_flex.ttf` (OFL 1.1, `assets/licenses`) keeps the optical size (8 to 144),
 * weight (400 to 800) and width (100 to 110) axes and Latin glyphs. Release builds have no copy.
 */
internal object FlexFallback {
    fun font(weight: FontWeight, settings: FontVariation.Settings): Font? =
        Font(R.font.roboto_flex, weight, variationSettings = settings)
}
