package dev.rmng.watch.wear.shots

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.wear.ui.motion.AnimatedStatusDot
import dev.rmng.watch.wear.ui.motion.DotState
import dev.rmng.watch.wear.ui.motion.MorphingLoader
import dev.rmng.watch.wear.ui.motion.ProvideLiveClock
import dev.rmng.watch.wear.ui.motion.RollingNumber
import dev.rmng.watch.wear.ui.theme.RmngColors
import dev.rmng.watch.wear.ui.theme.RmngType
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class PrimitiveShots {
    @get:Rule val rule = createComposeRule()

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    @Test fun rollingNumber() {
        var n by mutableIntStateOf(9)
        rule.setContent {
            Watch {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    RollingNumber(n, RmngType.NumXl, RmngColors.AttnHi)
                }
            }
        }
        rule.mainClock.advanceTimeBy(500)
        n = 12
        rule.frames("roll", 16, 48, 80, 112, 160, 240, 400)
    }

    @Test fun dotsAndLoader() {
        rule.setContent {
            Watch {
                ProvideLiveClock {
                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                            DotState.entries.forEach { AnimatedStatusDot(it, size = 16.dp) }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            MorphingLoader(size = 56.dp)
                            MorphingLoader(size = 56.dp, contained = true)
                        }
                    }
                }
            }
        }
        rule.frames("primitives", 16, 300, 600, 900, 1200)
    }
}
