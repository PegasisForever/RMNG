package dev.rmng.watch.wear.io

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.rmng.watch.shared.RmngJson
import dev.rmng.watch.shared.SummaryCache
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.shared.rmngDataStore
import dev.rmng.watch.wear.core.LiveRuns
import dev.rmng.watch.wear.core.RunEffect
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Where [LiveUpdates] keeps its runs, and whether it asked for the notification permission. */
interface RunStore {
    suspend fun load(): LiveRuns

    suspend fun save(runs: LiveRuns)

    suspend fun asked(): Boolean

    suspend fun setAsked()
}

/** [RunStore] in the app's one DataStore, so a run outlives the process that started it. */
class DataStoreRunStore(context: Context) : RunStore {
    private val store = context.applicationContext.rmngDataStore

    override suspend fun load(): LiveRuns =
        store.data.first()[RUNS]?.let { runCatching { RmngJson.decodeFromString(LiveRuns.serializer(), it) }.getOrNull() } ?: LiveRuns()

    override suspend fun save(runs: LiveRuns) {
        store.edit { if (runs.runs.isEmpty()) it.remove(RUNS) else it[RUNS] = RmngJson.encodeToString(LiveRuns.serializer(), runs) }
    }

    override suspend fun asked(): Boolean = store.data.first()[ASKED] ?: false

    override suspend fun setAsked() {
        store.edit { it[ASKED] = true }
    }

    companion object {
        val RUNS = stringPreferencesKey("wear.liveRuns")
        val ASKED = booleanPreferencesKey("wear.liveUpdates.asked")
    }
}

/**
 * Follows the agent runs the operator starts from the watch ([LiveRuns]), and shows each as a
 * Live Update ([LiveUpdateNotifier]). A send that went out calls [sent]. Every summary the watch
 * stores reaches [onSummary]: the app's own stream, the phone's data item, also with the app
 * closed. A swipe or Unpin reaches [dismissed]. In between, a timer in [scope] ends the runs
 * whose time ran out. It stops while the process is frozen or gone, and while the watch sleeps,
 * so [alarm] wakes [check] at the same time through [LiveUpdateReceiver]. [check] also runs when
 * the app opens, and the notification carries the deadline as its own timeout.
 *
 * The first run started without POST_NOTIFICATIONS sets [asking], once, and the open screen
 * asks for the permission with a one line reason.
 */
class LiveUpdates internal constructor(
    private val store: RunStore,
    private val surface: RunSurface,
    private val stored: suspend () -> WatchSummary?,
    private val scope: CoroutineScope,
    private val alarm: RunAlarm = RunAlarm.None,
    /** Where [sent] works: off the main thread on the watch. */
    private val work: CoroutineContext = EmptyCoroutineContext,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context, cache: SummaryCache, scope: CoroutineScope) :
        this(DataStoreRunStore(context), LiveUpdateNotifier(context), { cache.load() }, scope, SystemRunAlarm(context), Dispatchers.Default)

    private val mutex = Mutex()

    /** Read outside [mutex] by [onSummary], and written in [work] by [sent]. */
    @Volatile
    private var runs: LiveRuns? = null
    private var wake: Job? = null

    /**
     * The time this process set [alarm] to, null after it cancelled it. [UNKNOWN_ALARM] before
     * either, because an earlier process may have left one set.
     */
    private var alarmAt: Long? = UNKNOWN_ALARM

    private val _asking = MutableStateFlow(false)

    /** A run started without the notification permission, and the app has not asked for it yet. */
    val asking: StateFlow<Boolean> = _asking

    /**
     * The operator's message to [clone] went out at [at]. Runs in [scope], so a screen that
     * closes right after the send, as the tile's Continue does, does not cut it short. It runs in
     * [work], so the summary's decode and the notification's calls to the system stay off the
     * frames of the send's own animation.
     */
    fun sent(clone: String, at: Long) {
        scope.launch(work) {
            val summary = stored()
            val title = summary?.clone(clone)?.displayTitle ?: clone
            step { it.send(clone, title, at, summary) }
            if (!surface.permitted() && !store.asked()) _asking.value = true
        }
    }

    /** The watch stored [summary] at [at]. */
    suspend fun onSummary(summary: WatchSummary?, at: Long) {
        if (summary == null || runs?.runs?.isEmpty() == true) return
        step { it.summary(summary, at) }
    }

    /** Ends the runs whose time ran out. */
    suspend fun check() = step { it.tick(clock()) }

    /** The operator swiped away run [id] of [clone], or tapped its Unpin when [unpinned]. */
    suspend fun dismissed(clone: String, id: Long, unpinned: Boolean) = step { it.dismiss(clone, id, clock(), unpinned) }

    /** The operator answered the permission question. With [granted], the runs show at once. */
    fun answered(granted: Boolean) {
        _asking.value = false
        scope.launch {
            store.setAsked()
            if (!granted) return@launch
            mutex.withLock {
                val now = clock()
                load().showing().forEach { surface.show(it, now) }
            }
        }
    }

    private suspend fun step(f: (LiveRuns) -> LiveRuns.Step) = mutex.withLock {
        val before = load()
        val step = f(before)
        if (step.state != before) {
            runs = step.state
            store.save(step.state)
        }
        val now = clock()
        for (e in step.effects) {
            when (e) {
                is RunEffect.Show -> surface.show(e.run, now)
                is RunEffect.Hide -> surface.hide(e.clone)
            }
        }
        schedule(step.state, now)
    }

    private suspend fun load(): LiveRuns = runs ?: store.load().also { runs = it }

    private fun schedule(state: LiveRuns, now: Long) {
        wake?.cancel()
        val at = state.nextWake(now)
        if (at == null) {
            if (alarmAt != null) alarm.cancel()
            alarmAt = null
            return
        }
        // Every summary steps a run, and most leave its next wake where it was.
        if (at != alarmAt) alarm.set(at, now)
        alarmAt = at
        wake = scope.launch {
            delay((at - now).coerceAtLeast(0))
            // A new launch, so the step's own reschedule does not cancel it.
            scope.launch { check() }
        }
    }

    private companion object {
        const val UNKNOWN_ALARM = Long.MIN_VALUE
    }
}
