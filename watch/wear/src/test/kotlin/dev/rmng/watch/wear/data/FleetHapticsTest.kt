package dev.rmng.watch.wear.data

import android.content.Context
import android.os.Looper
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.shared.RmngJson
import dev.rmng.watch.shared.SseEvent
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.shared.rmngDataStore
import dev.rmng.watch.wear.core.FleetBeats
import dev.rmng.watch.wear.core.OwnAction
import dev.rmng.watch.wear.io.Haptic
import dev.rmng.watch.wear.io.Haptics
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The fleet haptics the open app's summary stream plays. The DataStore is one per sandbox, so
 * each test starts and ends with it empty: FleetRepositoryTest needs its first save to change it.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class FleetHapticsTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val played = CopyOnWriteArrayList<Haptic>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Each event comes a second after the last, so no two share a burst. */
    private var t = 0L
    private val beats = FleetBeats { t += 1_000; t }

    @Before fun clearStore() = runBlocking<Unit> { ctx.rmngDataStore.edit { it.clear() } }

    @After fun end() {
        scope.cancel()
        runBlocking { ctx.rmngDataStore.edit { it.clear() } }
    }

    private fun summary(a: CloneState, b: CloneState, attention: Boolean = false): SseEvent {
        val s = WatchSummary(
            attention = if (attention) listOf("we-b") else emptyList(),
            clones = listOf(CloneRow("we-a", "Fix login", a), CloneRow("we-b", "Bump deps", b, unread = attention)),
        )
        return SseEvent(data = RmngJson.encodeToString(WatchSummary.serializer(), s))
    }

    private val attention = SseEvent("attention", """{"id":"we-b"}""")

    /** Runs the stream of [events] until [count] haptics played or the stream is spent, then returns them. */
    private fun stream(vararg events: SseEvent, count: Int, setup: (FleetRepository) -> Unit = {}): List<Haptic> {
        var handled = 0
        val api = Proxy.newProxyInstance(RmngApi::class.java.classLoader, arrayOf(RmngApi::class.java)) { _, method, _ ->
            check(method.name == "summaryEvents") { "unexpected call ${method.name}" }
            flow {
                events.forEach {
                    emit(it)
                    handled++
                }
                awaitCancellation()
            }
        } as RmngApi
        val surfaces = SurfaceUpdater(requestTile = {}, requestComplication = {}, schedule = { _, _ -> })
        val repo = FleetRepository(api, SummaryCache(ctx), surfaces, Haptics.recording({ true }) { played += it }, scope, beats = beats)
        setup(repo)
        scope.launch { repo.runLive() }
        idleUntil { played.size >= count && handled >= events.size - 1 }
        // The last event's handling, if it plays nothing.
        idleFor(200)
        return played.toList()
    }

    @Test fun theStreamPlaysEachFleetEvent() {
        val heard = stream(
            summary(CloneState.IDLE, CloneState.WORKING),
            summary(CloneState.WORKING, CloneState.WORKING),
            summary(CloneState.WORKING, CloneState.IDLE),
            summary(CloneState.WORKING, CloneState.WORKING),
            // b stops and asks: the summary plays nothing, the attention event the double.
            summary(CloneState.WORKING, CloneState.IDLE, attention = true),
            attention,
            count = 4,
        )
        assertEquals(listOf(Haptic.RUN_STARTED, Haptic.RUN_ENDED, Haptic.RUN_STARTED, Haptic.NEEDS_YOU), heard)
    }

    /** A ring on screen plays the attention haptic with its ripple. Run changes still play here. */
    @Test fun aRingOnScreenPlaysTheAttentionHaptic() {
        val heard = stream(
            summary(CloneState.IDLE, CloneState.WORKING),
            summary(CloneState.WORKING, CloneState.IDLE, attention = true),
            attention,
            count = 1,
        ) { it.claimAttentionHaptics(true) }
        assertEquals(listOf(Haptic.RUN_STARTED), heard)
    }

    /** Dimmed, a run start plays nothing, while a run end and an attention event do. */
    @Test fun dimmedARunStartIsQuiet() {
        val heard = stream(
            summary(CloneState.IDLE, CloneState.WORKING),
            summary(CloneState.WORKING, CloneState.WORKING),
            summary(CloneState.WORKING, CloneState.IDLE),
            attention,
            count = 2,
        ) { it.dimmed = true }
        assertEquals(listOf(Haptic.RUN_ENDED, Haptic.NEEDS_YOU), heard)
    }

    /** The operator's own reply from the watch confirmed already: the run it starts is quiet. */
    @Test fun theOperatorsOwnRunStartIsQuiet() {
        beats.acted("we-a", OwnAction.STARTS_RUN)
        val heard = stream(
            summary(CloneState.IDLE, CloneState.IDLE),
            summary(CloneState.WORKING, CloneState.IDLE),
            summary(CloneState.IDLE, CloneState.IDLE),
            count = 1,
        )
        assertEquals(listOf(Haptic.RUN_ENDED), heard)
    }

    private fun idleUntil(timeoutMs: Long = 10_000, done: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        val looper = shadowOf(Looper.getMainLooper())
        while (true) {
            looper.idle()
            if (done()) return
            check(System.nanoTime() < end) { "timed out with $played" }
            Thread.sleep(5)
        }
    }

    private fun idleFor(ms: Long) {
        val end = System.nanoTime() + ms * 1_000_000
        val looper = shadowOf(Looper.getMainLooper())
        while (System.nanoTime() < end) {
            looper.idle()
            Thread.sleep(5)
        }
    }
}
