package dev.rmng.watch.wear.talk

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Keeps the app in the foreground for a call: [TalkService] on the watch, a fake in tests. */
interface TalkHost {
    /** Starts the microphone foreground service. Call it from the visible activity. */
    fun start(title: String)

    /** Stops it. */
    fun stop()
}

/**
 * The app's one Talk call, if any. Nothing runs while there is none.
 *
 * [start] runs a call from the session screen, [end] ends it. A call that ends by itself leaves.
 * A failed one stays, so its screen can say why and offer Retry, until [end]. [shown] is the
 * call screen's report that it shows, resumed and not dimmed, which a proposal needs to run.
 */
class TalkController(
    private val host: TalkHost,
    private val newCall: (target: TalkTarget, shown: StateFlow<Boolean>, onStopped: (TalkCall) -> Unit) -> TalkCall,
) {
    private val _call = MutableStateFlow<TalkCall?>(null)
    val call: StateFlow<TalkCall?> = _call.asStateFlow()

    /** Set by the call screen. */
    val shown = MutableStateFlow(false)

    /** True while a call runs or starts. Auto read aloud stays quiet then. */
    val busy: Boolean get() = _call.value?.active == true

    /** Starts a call about [target], ending any other. A second start for the same running call does nothing. */
    fun start(target: TalkTarget) {
        val old = _call.value
        if (old != null && old.active && old.target.clone == target.clone && old.target.sid == target.sid) return
        old?.end(TalkEnd.OPERATOR)
        val c = newCall(target, shown, ::stopped)
        _call.value = c
        host.start(target.title)
        c.start()
    }

    /** End, Back, the notification's End: ends the call, or closes a failed call's screen. */
    fun end() {
        val c = _call.value ?: return
        _call.value = null
        c.end(TalkEnd.OPERATOR)
        if (!c.active) host.stop()
    }

    /** Retry on a failed call: a fresh call about the same session. */
    fun retry() {
        val c = _call.value ?: return
        if (c.active) return
        _call.value = null
        start(c.target)
    }

    /** Audio focus, from the service. */
    fun focus(lost: Boolean) {
        _call.value?.focus(lost)
    }

    /** The foreground service could not start: the call cannot hold the mic. */
    fun serviceFailed(reason: String) {
        _call.value?.serviceFailed(reason)
    }

    private fun stopped(c: TalkCall) {
        // A newer call keeps the service it started.
        val now = _call.value
        if (now == null || now === c || !now.active) host.stop()
        // An ended call leaves the screen. A failed one stays to say why.
        if (_call.value === c && c.ui.value.phase == TalkPhase.ENDED) _call.value = null
    }
}
