package dev.rmng.watch.wear.shots

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import dev.rmng.watch.wear.ui.ScreenshotView
import dev.rmng.watch.wear.ui.ShotUi
import dev.rmng.watch.wear.ui.UsageView
import java.time.OffsetDateTime
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = Screens.LARGE)
class UsageShotShots {
    @get:Rule val rule = createComposeRule()

    private val now = OffsetDateTime.parse("2026-11-30T05:00:00Z").toInstant().toEpochMilli()

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    @Test fun usageSweepsIn() {
        rule.setContent { Watch { UsageView(ShotData.accounts, now) } }
        rule.frames("usage", 16, 150, 300, 500, 800, 1200, 1800)
    }

    @Test fun usageLoadingAndEmpty() {
        var accounts by mutableStateOf<List<dev.rmng.watch.shared.AccountRow>?>(null)
        rule.setContent { Watch { UsageView(accounts, now) } }
        rule.frames("usage-loading", 400)
        accounts = emptyList()
        rule.frames("usage-empty", 900)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun usageSmall() {
        rule.setContent { Watch { UsageView(ShotData.accounts, now) } }
        rule.frames("usage-small", 1800)
    }

    /** Twelve accounts: the selected one's gauges, then the other eleven by 7 day use. */
    @Test fun usageWithManyAccounts() {
        rule.setContent { Watch { UsageView(ShotData.manyAccounts, now) } }
        rule.frames("usage-many", 1800)
    }

    /** Scrolled to the rows: the first ones under the center, and the end of the list. */
    @Test fun usageRows() {
        rule.setContent { Watch { UsageView(ShotData.manyAccounts, now, rememberTransformingLazyColumnState(initialAnchorItemIndex = 4)) } }
        rule.frames("usage-many-rows", 1800)
    }

    @Test fun usageRowsEnd() {
        rule.setContent { Watch { UsageView(ShotData.manyAccounts, now, rememberTransformingLazyColumnState(initialAnchorItemIndex = 12)) } }
        rule.frames("usage-many-end", 1800)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun usageWithManyAccountsSmall() {
        rule.setContent { Watch { UsageView(ShotData.manyAccounts, now) } }
        rule.frames("usage-many-small", 1800)
    }

    @Config(qualifiers = Screens.SMALL)
    @Test fun usageRowsSmall() {
        rule.setContent { Watch { UsageView(ShotData.manyAccounts, now, rememberTransformingLazyColumnState(initialAnchorItemIndex = 4)) } }
        rule.frames("usage-many-rows-small", 1800)
    }

    @Test fun screenshotBlursUp() {
        var ui by mutableStateOf(ShotUi(loading = true))
        rule.setContent { Watch { ScreenshotView("we-142", ui, onRefresh = {}, onOpenOnPhone = {}) } }
        rule.frames("shot-loading", 16, 500)
        ui = ShotUi(shotDesktop(dark = false))
        rule.frames("shot-arrive", 16, 90, 180, 300, 600)
        ui = ui.copy(loading = true)
        rule.frames("shot-refresh", 300)
        ui = ShotUi(shotDesktop(dark = true))
        rule.frames("shot-replace", 120, 260, 600)
    }

    @Test fun screenshotError() {
        rule.setContent { Watch { ScreenshotView("we-142", ShotUi(error = "HTTP 502: no display"), onRefresh = {}) } }
        rule.frames("shot-error", 300)
    }
}

/** A made up clone desktop: a wallpaper, a terminal and an editor window. */
internal fun shotDesktop(dark: Boolean): ImageBitmap {
    val b = Bitmap.createBitmap(912, 570, Bitmap.Config.ARGB_8888)
    val c = Canvas(b)
    val p = Paint(Paint.ANTI_ALIAS_FLAG)
    p.shader = android.graphics.LinearGradient(0f, 0f, 912f, 570f, if (dark) 0xFF1E293B.toInt() else 0xFF2563EB.toInt(), if (dark) 0xFF0F172A.toInt() else 0xFF7C3AED.toInt(), android.graphics.Shader.TileMode.CLAMP)
    c.drawRect(0f, 0f, 912f, 570f, p)
    p.shader = null
    p.color = 0xFF111827.toInt()
    c.drawRoundRect(RectF(40f, 60f, 470f, 420f), 14f, 14f, p)
    p.color = 0xFF374151.toInt()
    c.drawRoundRect(RectF(40f, 60f, 470f, 92f), 14f, 14f, p)
    p.color = 0xFF4ADE80.toInt()
    for (i in 0 until 9) c.drawRect(60f, 110f + i * 32f, 60f + 120f + (i * 53 % 230), 124f + i * 32f, p)
    p.color = 0xFFF9FAFB.toInt()
    c.drawRoundRect(RectF(400f, 150f, 870f, 520f), 14f, 14f, p)
    p.color = 0xFFE5E7EB.toInt()
    c.drawRoundRect(RectF(400f, 150f, 870f, 182f), 14f, 14f, p)
    p.color = if (dark) 0xFFF43F5E.toInt() else 0xFF3B82F6.toInt()
    for (i in 0 until 8) c.drawRect(430f, 205f + i * 36f, 430f + 160f + (i * 71 % 230), 219f + i * 36f, p)
    p.color = 0xCC000000.toInt()
    c.drawRect(0f, 540f, 912f, 570f, p)
    return b.asImageBitmap()
}
