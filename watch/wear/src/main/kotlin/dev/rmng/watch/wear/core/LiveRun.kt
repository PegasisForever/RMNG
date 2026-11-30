package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.CloneState
import dev.rmng.watch.shared.WatchSummary
import kotlinx.serialization.Serializable

/** What a summary says about the clone of a [LiveRun]. */
@Serializable
enum class RunPhase {
    /** The clone left the summary: archived or removed. */
    GONE,
    OFFLINE,

    /** More sessions wait than at any point since the send: the agent asks something new. */
    ASKING,

    /** The clone is in the summary's `attention` list: it stopped and needs the operator. */
    ATTENTION,

    /** The clone reads working, or one of its sessions is busy. */
    WORKING,
    IDLE,

    /** No reading. */
    UNKNOWN,
    ;

    companion object {
        /**
         * The phase of [clone] in [summary]. [waitingFloor] is the fewest waiting sessions seen
         * since the send, or null before the first count: then no count reads as [ASKING]. So a
         * session that already waited (another session's permission prompt) is not new.
         */
        fun of(summary: WatchSummary, clone: String, waitingFloor: Int?): RunPhase {
            val row = summary.clone(clone) ?: return GONE
            val waiting = row.sessions?.waiting
            return when {
                row.state == CloneState.OFFLINE -> OFFLINE
                waitingFloor != null && waiting != null && waiting > waitingFloor -> ASKING
                clone in summary.attention -> ATTENTION
                row.state == CloneState.WORKING || (row.sessions?.busy ?: 0) > 0 -> WORKING
                row.state == CloneState.IDLE -> IDLE
                else -> UNKNOWN
            }
        }
    }
}

/**
 * One agent run on the operator's reply, from a send on the watch until the summary shows the
 * clone waiting or idle, or until [LiveRuns.TIMEOUT_MS] passes with no sign of work. While it
 * runs and the operator has not dismissed it, the watch shows its Live Update.
 */
@Serializable
data class LiveRun(
    val clone: String,
    /** The clone's title, as the fleet list shows it. */
    val title: String,
    /** Epoch ms of the run's first send. A delete intent names the run by it. */
    val id: Long,
    /** Epoch ms of the newest send. The chronometer counts from it. */
    val sentAt: Long,
    /** Epoch ms when the run ends with no sign of work. The notification times out then too. */
    val deadline: Long,
    /** A summary stored after the newest send showed the clone working. */
    val armed: Boolean = false,
    /**
     * The fewest waiting sessions in the summaries since the newest send, or null before the
     * first. The stored summary does not set it: the phone pushes a change of session counts
     * alone without urgency, so the stored counts can be old.
     */
    val waitingFloor: Int? = null,
    /** What the newest summary said: the one stored at the send, until a newer one comes. */
    val phase: RunPhase = RunPhase.UNKNOWN,
    /** The operator swiped it away or tapped Unpin: it stays hidden until the run ends. */
    val dismissed: Boolean = false,
)

/** Why a Live Update goes. */
enum class HideWhy { NEEDS_YOU, IDLE, OFFLINE, TIMEOUT, UNPINNED, DISMISSED }

/** What the watch does about a step of [LiveRuns]. */
sealed interface RunEffect {
    /** Posts or updates the Live Update of [run]. */
    data class Show(val run: LiveRun) : RunEffect

    /** Removes the Live Update of [clone]. */
    data class Hide(val clone: String, val why: HideWhy) : RunEffect
}

/**
 * The runs the watch follows, one per clone, and the rules that start and end them. Pure: the
 * caller stores the state and carries out the effects.
 *
 * - A send starts a run, or restarts the clone's run: the chronometer, the timeout and the wait
 *   for a sign of work start again. A dismissed run stays dismissed.
 * - Only a summary stored after the newest send counts. One that shows the clone working arms
 *   the run, and moves the timeout to [TIMEOUT_MS] after it, in steps of at least [EXTEND_MS].
 * - The run ends when the clone goes offline or leaves the summary, or a session asks something
 *   new. It also ends when the clone needs the operator or reads idle, once the run is armed or
 *   [GRACE_MS] after the send. Before that, the clone may not have started on the reply yet.
 * - A dismissal hides the run until it ends. A run with no news ends at its deadline.
 */
@Serializable
data class LiveRuns(val runs: Map<String, LiveRun> = emptyMap()) {
    data class Step(val state: LiveRuns, val effects: List<RunEffect> = emptyList())

    /** The operator's message to [clone] went out at [at]. [summary] is the stored one. */
    fun send(clone: String, title: String, at: Long, summary: WatchSummary?): Step {
        val (state, effects) = tick(at)
        val old = state.runs[clone]
        val phase = summary?.let { RunPhase.of(it, clone, null) }?.takeUnless { it == RunPhase.GONE } ?: RunPhase.UNKNOWN
        val run = LiveRun(
            clone = clone,
            title = title,
            id = old?.id ?: at,
            sentAt = at,
            deadline = at + TIMEOUT_MS,
            phase = phase,
            dismissed = old?.dismissed ?: false,
        )
        val show = if (run.dismissed) emptyList() else listOf(RunEffect.Show(run))
        return Step(LiveRuns(state.runs + (clone to run)), effects + show)
    }

    /** A summary stored at [at]. Its news wins over the grace check on the older phase. */
    fun summary(summary: WatchSummary, at: Long): Step {
        val (state, effects) = expire(at, grace = false)
        val out = effects.toMutableList()
        val next = state.runs.toMutableMap()
        for (run in state.runs.values) {
            if (at < run.sentAt) continue
            val phase = RunPhase.of(summary, run.clone, run.waitingFloor)
            val waiting = summary.clone(run.clone)?.sessions?.waiting
            val floor = if (waiting == null) run.waitingFloor else minOf(run.waitingFloor ?: waiting, waiting)
            val settled = run.armed || at - run.sentAt >= GRACE_MS
            val end = when (phase) {
                RunPhase.GONE, RunPhase.OFFLINE -> HideWhy.OFFLINE
                RunPhase.ASKING -> HideWhy.NEEDS_YOU
                RunPhase.ATTENTION -> HideWhy.NEEDS_YOU.takeIf { settled }
                RunPhase.IDLE -> HideWhy.IDLE.takeIf { settled }
                RunPhase.WORKING, RunPhase.UNKNOWN -> null
            }
            if (end != null) {
                next -= run.clone
                out += RunEffect.Hide(run.clone, end)
                continue
            }
            var updated = run.copy(phase = phase, waitingFloor = floor)
            if (phase == RunPhase.WORKING) {
                updated = updated.copy(armed = true)
                val later = at + TIMEOUT_MS
                if (later - run.deadline >= EXTEND_MS) {
                    updated = updated.copy(deadline = later)
                    if (!run.dismissed) out += RunEffect.Show(updated)
                }
            }
            next[run.clone] = updated
        }
        return Step(LiveRuns(next), out)
    }

    /**
     * The time is [now]: ends the runs past their deadline, and the runs not armed by
     * [GRACE_MS] after their send whose newest summary has the clone needing the operator or idle.
     */
    fun tick(now: Long): Step = expire(now, grace = true)

    private fun expire(now: Long, grace: Boolean): Step {
        val out = mutableListOf<RunEffect>()
        val next = runs.filterValues { run ->
            val why = when {
                now >= run.deadline -> HideWhy.TIMEOUT
                !grace || run.armed || now - run.sentAt < GRACE_MS -> null
                run.phase == RunPhase.ATTENTION -> HideWhy.NEEDS_YOU
                run.phase == RunPhase.IDLE -> HideWhy.IDLE
                else -> null
            }
            if (why != null) out += RunEffect.Hide(run.clone, why)
            why == null
        }
        return Step(if (out.isEmpty()) this else LiveRuns(next), out)
    }

    /**
     * The operator dismissed the Live Update of run [id] of [clone] at [now]: a swipe, or Unpin
     * when [unpinned]. A dismissal of an earlier run of the clone changes nothing.
     */
    fun dismiss(clone: String, id: Long, now: Long, unpinned: Boolean): Step {
        val (state, effects) = tick(now)
        val run = state.runs[clone]
        val why = if (unpinned) HideWhy.UNPINNED else HideWhy.DISMISSED
        if (run == null || run.id != id || run.dismissed) {
            // Unpin on a notification the watch still shows: take it down whatever the state.
            return Step(state, if (unpinned) effects + RunEffect.Hide(clone, why) else effects)
        }
        return Step(LiveRuns(state.runs + (clone to run.copy(dismissed = true))), effects + RunEffect.Hide(clone, why))
    }

    /** The runs whose Live Update shows. */
    fun showing(): List<LiveRun> = runs.values.filterNot { it.dismissed }

    /** The next time after [now] that [tick] can end a run, or null with no runs. */
    fun nextWake(now: Long): Long? = runs.values.minOfOrNull { run ->
        val grace = run.sentAt + GRACE_MS
        if (run.armed || grace <= now) run.deadline else minOf(run.deadline, grace)
    }

    companion object {
        /** A run with no summary showing the clone working for this long ends. */
        const val TIMEOUT_MS = 30 * 60_000L

        /** How long after a send the summary may still show the clone as it was before. */
        const val GRACE_MS = 90_000L

        /** The least a summary moves the deadline, so the notification updates rarely. */
        const val EXTEND_MS = 5 * 60_000L
    }
}
