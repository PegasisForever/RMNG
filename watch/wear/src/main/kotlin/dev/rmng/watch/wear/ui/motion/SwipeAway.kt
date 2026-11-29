package dev.rmng.watch.wear.ui.motion

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.wear.compose.foundation.BasicSwipeToDismissBox
import androidx.wear.compose.foundation.rememberSwipeToDismissBoxState

/**
 * A layer over a screen (the voice orb, the reply list) that the back gesture closes, and not
 * the screen under it. On API 36 and later that is the system back gesture. On API 34 and 35
 * Wear dismisses by its own swipe, so the layer takes the swipe itself, before the navigation
 * host can close the whole screen.
 */
@Composable
fun SwipeAway(enabled: Boolean, onDismiss: () -> Unit, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val dismiss by rememberUpdatedState(onDismiss)
    BackHandler(enabled = enabled) { dismiss() }
    if (Build.VERSION.SDK_INT <= 35) {
        val state = rememberSwipeToDismissBoxState()
        BasicSwipeToDismissBox(onDismissed = { dismiss() }, state = state, modifier = modifier, userSwipeEnabled = enabled) { isBackground ->
            if (!isBackground) Box(content = content)
        }
    } else {
        Box(modifier, content = content)
    }
}
