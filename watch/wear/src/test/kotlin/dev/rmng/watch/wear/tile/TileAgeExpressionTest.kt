package dev.rmng.watch.wear.tile

import android.icu.util.ULocale
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.wear.protolayout.expression.pipeline.DynamicTypeBindingRequest
import androidx.wear.protolayout.expression.pipeline.DynamicTypeEvaluator
import androidx.wear.protolayout.expression.pipeline.DynamicTypeValueReceiver
import androidx.wear.protolayout.expression.pipeline.PlatformTimeUpdateNotifier
import androidx.wear.protolayout.expression.pipeline.QuotaManager
import java.time.Instant
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The tile's age line as the renderer evaluates it: the dynamic expressions read the same as
 * [TileAge.text] at every age, and count up on the platform clock's ticks with no new layout.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class TileAgeExpressionTest {
    private val savedAt = 1_764_400_000_000L
    private var now = Instant.ofEpochMilli(savedAt)
    private var tick: Runnable? = null
    private var cost = 0

    private val evaluator = DynamicTypeEvaluator(
        DynamicTypeEvaluator.Config.Builder()
            .setClock { now }
            .setPlatformTimeUpdateNotifier(
                object : PlatformTimeUpdateNotifier {
                    override fun setReceiver(executor: Executor, tick: Runnable) {
                        this@TileAgeExpressionTest.tick = tick
                    }

                    override fun clearReceiver() {
                        tick = null
                    }
                },
            )
            .setDynamicTypesQuotaManager(
                object : QuotaManager {
                    override fun tryAcquireQuota(quota: Int): Boolean {
                        cost += quota
                        return true
                    }

                    override fun releaseQuota(quota: Int) {}
                },
            )
            .build(),
    )

    private class Last<T : Any> : DynamicTypeValueReceiver<T> {
        var value: T? = null

        override fun onData(newData: T) {
            value = newData
        }

        override fun onInvalidated() {
            value = null
        }
    }

    private val text = Last<String>()
    private val color = Last<Int>()

    private fun bind() {
        val (t, c) = ageExpressions(savedAt)
        val direct = Executor { it.run() }
        evaluator.bind(DynamicTypeBindingRequest.forDynamicString(t, ULocale.US, direct, text)).startEvaluation()
        evaluator.bind(DynamicTypeBindingRequest.forDynamicColor(c, direct, color)).startEvaluation()
    }

    private fun advanceTo(ageMs: Long) {
        now = Instant.ofEpochMilli(savedAt + ageMs)
        tick!!.run()
    }

    @Test fun theLineCountsUpOnTheClockAlone() {
        bind()
        assertEquals("Just now", text.value)
        val min = 60_000L
        for (age in listOf(59_000L, min, 59 * min, 60 * min, 23 * 60 * min + 59 * min, 24 * 60 * min, 3 * 24 * 60 * min)) {
            advanceTo(age)
            assertEquals("at $age ms", TileAge.text(age), text.value)
        }
    }

    @Test fun theLineTurnsAmberWhenStale() {
        bind()
        val min = 60_000L
        advanceTo(TileAge.STALE_MINUTES * min - 1_000)
        assertEquals(TileColors.OnSurfaceVar.staticArgb, color.value)
        advanceTo(TileAge.STALE_MINUTES * min)
        assertEquals(TileColors.WaitTx.staticArgb, color.value)
    }

    /** A clock set back reads as just now, as [TileAge.text] reads it. */
    @Test fun aClockSetBackReadsJustNow() {
        bind()
        advanceTo(-5 * 60_000L)
        assertEquals("Just now", text.value)
    }

    /**
     * The renderer caps a layout's dynamic nodes (400 in protolayout-renderer 1.4.2), and past
     * the cap shows the static values. The age line takes a small share of it.
     */
    @Test fun theLineStaysFarUnderTheRenderersNodeCap() {
        bind()
        assertTrue("cost $cost", cost in 1..120)
        println("Tile age line dynamic node cost: $cost")
    }
}
