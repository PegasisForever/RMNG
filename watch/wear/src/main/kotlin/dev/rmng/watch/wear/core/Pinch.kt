package dev.rmng.watch.wear.core

import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.CloneRow
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.shared.WatchSummary

/** What a double pinch does on the session screen. */
enum class SessionPinch {
    NONE,

    /** Back to the newest row, for a transcript the operator scrolled up. */
    TO_END,

    /** Speak, which opens the voice screen. */
    SPEAK,

    /** Talk, which starts a call with Gemini about a waiting session. It sends nothing. */
    TALK,
}

/** What a double pinch does on the Talk call screen. */
enum class TalkPinch {
    NONE,

    /** Confirm on the proposal card: runs the action the card shows. */
    CONFIRM,

    /** Stops Gemini's audio and opens the mic, as a tap does. */
    INTERRUPT,
}

/** What a double pinch does on the voice screen. */
enum class VoicePinch {
    NONE,

    /** Send now, with the heard words on screen. */
    SEND,

    /** Try again, after a miss. */
    RETRY,
}

/**
 * A card list's pinch, for the card of [id]. While the card is in plain view ([open]), the pinch
 * opens it. Otherwise the list takes the pinch and brings the card into view first.
 */
data class CardPinch(val id: String, val open: Boolean)

/**
 * Which element takes the double pinch, Wear OS 7's primary gesture action, on each screen. One
 * element at a time takes it, and a tap or the crown there does the same. A pinch never answers a
 * waiting session (a question or a permission prompt), never presses Esc or a number key, never
 * interrupts, and never sends without the voice screen in between, where the words show first.
 * The one exception is Confirm on a Talk proposal card, whose exact action shows on the card.
 */
object Pinch {
    /**
     * The session screen: the newest row first, then Speak. [shown]: the session is the deck's
     * shown one, fully open. [loading]: its transcript has no rows yet. [covered]: the voice
     * screen, the reply list or a Talk call is open over it. [waiting]: it waits on a question
     * or a permission prompt, where the pinch starts Talk, which sends nothing ([canTalk]).
     * [following]: the thread follows its newest row. [canSpeak]: Speak is enabled.
     */
    fun session(
        shown: Boolean,
        loading: Boolean,
        covered: Boolean,
        waiting: Boolean,
        following: Boolean,
        canSpeak: Boolean,
        canTalk: Boolean = false,
    ): SessionPinch = when {
        !shown || loading || covered -> SessionPinch.NONE
        waiting -> if (canTalk) SessionPinch.TALK else SessionPinch.NONE
        !following -> SessionPinch.TO_END
        canSpeak -> SessionPinch.SPEAK
        else -> SessionPinch.NONE
    }

    /**
     * The voice screen. [interrupt]: "Interrupt and speak" opened it. [answers]: its text would
     * answer a waiting session. [leaving]: it is closing. [heard]: it listens and shows words.
     * [canRetry]: a miss offers Try again.
     */
    fun voice(interrupt: Boolean, answers: Boolean, leaving: Boolean, heard: Boolean, canRetry: Boolean): VoicePinch = when {
        interrupt || answers || leaving -> VoicePinch.NONE
        heard -> VoicePinch.SEND
        canRetry -> VoicePinch.RETRY
        else -> VoicePinch.NONE
    }

    /**
     * The Talk call screen. [live]: the call is connected, with the screen awake. A [card] takes
     * the pinch for Confirm, except during its countdown ([countdown], where Undo shows) and
     * while a tap's action runs ([confirming]). Without a card, the pinch interrupts Gemini while
     * it talks ([modelSpeaking]). End never takes it.
     */
    fun talk(live: Boolean, card: Boolean, countdown: Boolean, confirming: Boolean, modelSpeaking: Boolean): TalkPinch = when {
        !live -> TalkPinch.NONE
        card -> if (countdown || confirming) TalkPinch.NONE else TalkPinch.CONFIRM
        modelSpeaking -> TalkPinch.INTERRUPT
        else -> TalkPinch.NONE
    }

    /**
     * The fleet: the clone the count leads with ([AttentionLead]), while nothing is open over
     * the fleet ([front]). [shows]: the card is in plain view. Null for none.
     */
    fun fleet(summary: WatchSummary?, front: Boolean, shows: (String) -> Boolean): CardPinch? {
        if (!front || summary == null) return null
        return AttentionLead.of(summary)?.id?.let { CardPinch(it, open = shows(it)) }
    }

    /** The clone screen: Sessions, when a session of the clone waits and the button shows. */
    fun clone(row: CloneRow?, front: Boolean, sessionsShows: Boolean): Boolean =
        front && sessionsShows && (row?.sessions?.waiting ?: 0) > 0

    /** The sessions list: the first waiting session in [order]. [shows]: its card is in plain view. */
    fun sessions(order: List<AgentSession>?, front: Boolean, shows: (String) -> Boolean): CardPinch? {
        if (!front) return null
        return order?.firstOrNull { it.status == SessionStatus.WAITING }?.id?.let { CardPinch(it, open = shows(it)) }
    }
}
