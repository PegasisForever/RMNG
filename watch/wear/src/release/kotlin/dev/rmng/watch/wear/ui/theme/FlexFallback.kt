package dev.rmng.watch.wear.ui.theme

import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight

/** Release builds bundle no Roboto Flex: the watch's system font is the only source. */
internal object FlexFallback {
    @Suppress("UNUSED_PARAMETER")
    fun font(weight: FontWeight, settings: FontVariation.Settings): Font? = null
}
