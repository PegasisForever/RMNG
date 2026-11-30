package dev.rmng.watch.wear.data

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.shared.SseEvent
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.wear.core.Fixtures
import dev.rmng.watch.wear.core.Link
import dev.rmng.watch.wear.io.Haptics
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The summary stream is read and decoded off the main thread, and its events are handled on
 * the main thread in the order they arrived.
 *
 * The app's DataStore is a process-wide singleton, so this class keeps to one test.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class FleetRepositoryTest {
    @Test fun theStreamIsDecodedOffTheMainThreadAndHandledOnItInOrder() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val main = Thread.currentThread()
        val json = Fixtures.text("watch_summary.json")
        val streamThreads = CopyOnWriteArrayList<Thread>()
        val handlerThreads = CopyOnWriteArrayList<Thread>()
        val handled = CopyOnWriteArrayList<String>()
        val api = api {
            flow {
                streamThreads += Thread.currentThread()
                emit(SseEvent(data = json))
                // The same summary again: the cache keeps it, so the tile hears of it once.
                emit(SseEvent(data = json))
                emit(SseEvent("attention", """{"id":"pega-we-131"}"""))
                awaitCancellation()
            }
        }
        val surfaces = SurfaceUpdater(
            requestTile = {
                handlerThreads += Thread.currentThread()
                handled += "tile"
            },
            requestComplication = {},
            schedule = { _, _ -> },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val repo = FleetRepository(api, SummaryCache(ctx), surfaces, Haptics(ctx) { false }, scope)
            scope.launch {
                repo.attention.collect {
                    handlerThreads += Thread.currentThread()
                    handled += "attention:${it.id}"
                }
            }
            scope.launch { repo.runLive() }
            idleUntil { handled.size >= 2 && repo.summary.value != null }

            assertEquals(listOf("tile", "attention:pega-we-131"), handled)
            assertEquals(Fixtures.summary(), repo.summary.value)
            assertEquals(Link.LIVE, repo.live.value.link)
            assertEquals(1, streamThreads.size)
            assertNotEquals(main, streamThreads.single())
            assertTrue(handlerThreads.all { it === main })
        } finally {
            scope.cancel()
        }
    }

    /** An API whose only call is [summaryEvents]. */
    private fun api(summaryEvents: () -> Flow<SseEvent>): RmngApi =
        Proxy.newProxyInstance(RmngApi::class.java.classLoader, arrayOf(RmngApi::class.java)) { _, method, _ ->
            check(method.name == "summaryEvents") { "unexpected call ${method.name}" }
            summaryEvents()
        } as RmngApi

    /** Runs the main looper until [done], while the stream and DataStore work on their own threads. */
    private fun idleUntil(timeoutMs: Long = 10_000, done: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        val looper = shadowOf(Looper.getMainLooper())
        while (true) {
            looper.idle()
            if (done()) return
            check(System.nanoTime() < end) { "timed out" }
            Thread.sleep(5)
        }
    }
}
