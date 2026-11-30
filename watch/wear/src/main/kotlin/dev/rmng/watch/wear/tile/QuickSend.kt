package dev.rmng.watch.wear.tile

import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.shared.SendVia
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.wear.core.SendFailure
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.ceil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Where the tile's Continue goes, from the clone's sessions. */
sealed interface QuickTarget {
    /** The one session that waits for the operator's next prompt. */
    data class Send(val session: AgentSession) : QuickTarget

    /**
     * Not exactly one such session: the app opens the clone instead. [openWaiting] when one
     * session has a dialog open, so the app opens that session at its question.
     */
    data class Open(val openWaiting: Boolean) : QuickTarget
}

/** One step of a Continue from the tile. */
sealed interface QuickStage {
    /** Reading the clone's sessions. */
    data object Finding : QuickStage

    /** The countdown before the send, which Undo stops. */
    data class Counting(val session: AgentSession) : QuickStage

    data class Sending(val session: AgentSession) : QuickStage

    data class Sent(val session: AgentSession, val via: SendVia?) : QuickStage

    /** The sessions could not be read ([session] null), or the send failed or may not have gone out. */
    data class Failed(val session: AgentSession?, val failure: SendFailure) : QuickStage

    /** The operator pressed Undo: nothing was sent. */
    data object Undone : QuickStage

    /** The app opens the clone instead of sending. */
    data class Open(val openWaiting: Boolean) : QuickStage
}

/** Nothing more happens in this stage unless the operator acts: sent, failed, undone or opened. */
val QuickStage.ended: Boolean
    get() = this is QuickStage.Sent || this is QuickStage.Failed || this == QuickStage.Undone || this is QuickStage.Open

object QuickSend {
    /** The reply Continue sends: the first of the app's default quick replies. */
    const val TEXT = "continue"

    const val COUNTDOWN_MS = 3_000L

    /**
     * The session "continue" goes to. A session with a dialog open (status waiting) never gets
     * it: typed text and Enter can pick a menu option or answer a permission prompt, so the app
     * opens the clone at that question instead. Otherwise the reply goes to the one idle session
     * that takes messages: the agent finished its turn and waits for the next prompt. None, or
     * more than one, opens the clone so the operator picks.
     */
    fun target(sessions: List<AgentSession>): QuickTarget {
        val dialogs = sessions.count { it.status == SessionStatus.WAITING }
        if (dialogs > 0) return QuickTarget.Open(openWaiting = dialogs == 1)
        val ready = sessions.filter { it.canSend && it.status == SessionStatus.IDLE }
        return ready.singleOrNull()?.let { QuickTarget.Send(it) } ?: QuickTarget.Open(openWaiting = false)
    }

    /**
     * Whether a tap on the tile's Continue for [clone] starts a new Continue in place of
     * [current]. It does unless [current] is for the same clone and still runs: a tap for
     * another clone, or one after [current] ended, never reuses [current]'s session or result.
     */
    fun startsAnew(current: QuickSender?, clone: String): Boolean =
        current == null || current.clone != clone || current.stage.value.ended

    /** The whole seconds left on the countdown, 3 to 1, when [left] of it (1 to 0) remains. */
    fun secondsLeft(left: Float): Int {
        val seconds = COUNTDOWN_MS / 1000
        return ceil(left.coerceIn(0f, 1f) * seconds - 1e-4f).toInt().coerceIn(1, seconds.toInt())
    }
}

/**
 * Runs one Continue for [clone]: reads its sessions, counts down [QuickSend.COUNTDOWN_MS],
 * then sends [QuickSend.TEXT] with priority "next", as the session screen sends. Everything
 * runs in [scope], so cancelling it (the screen swiped away) before the send stops the send.
 * [onSent] hears a delivered send, with the epoch ms it started at.
 */
class QuickSender(
    private val api: RmngApi,
    val clone: String,
    private val scope: CoroutineScope,
    private val onSent: (at: Long) -> Unit = {},
) {
    private val _stage = MutableStateFlow<QuickStage>(QuickStage.Finding)
    val stage: StateFlow<QuickStage> = _stage

    private var job: Job? = null

    /** Starts reading the sessions. Once only. */
    fun start() {
        if (job != null) return
        job = scope.launch { find() }
    }

    /** Stops the countdown. Does nothing once the send started. */
    fun undo() {
        if (_stage.value !is QuickStage.Counting && _stage.value != QuickStage.Finding) return
        job?.cancel()
        _stage.value = QuickStage.Undone
    }

    /**
     * Starts over after a failure: reads the sessions again, picks the target again
     * ([QuickSend.target]), and counts down again with Undo. The session the failed send went to
     * may have opened a dialog or started a turn since. Not after a send that may have gone out
     * ([SendFailure.unsure]): the text may already be typed.
     */
    fun retry() {
        val failed = _stage.value as? QuickStage.Failed ?: return
        if (failed.failure.unsure) return
        job = scope.launch { find() }
    }

    private suspend fun find() {
        _stage.value = QuickStage.Finding
        val sessions = try {
            api.sessions(clone)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Reading changes nothing on the server: never "maybe sent".
            _stage.value = QuickStage.Failed(null, SendFailure.of(e).copy(unsure = false))
            return
        }
        when (val target = QuickSend.target(sessions)) {
            is QuickTarget.Open -> _stage.value = QuickStage.Open(target.openWaiting)
            is QuickTarget.Send -> {
                _stage.value = QuickStage.Counting(target.session)
                delay(QuickSend.COUNTDOWN_MS)
                send(target.session)
            }
        }
    }

    private suspend fun send(session: AgentSession) {
        _stage.value = QuickStage.Sending(session)
        val at = System.currentTimeMillis()
        _stage.value = try {
            val r = api.sendToSession(clone, session.id, QuickSend.TEXT, now = false)
            onSent(at)
            QuickStage.Sent(session, r.via)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            QuickStage.Failed(session, SendFailure.of(e))
        }
    }
}
