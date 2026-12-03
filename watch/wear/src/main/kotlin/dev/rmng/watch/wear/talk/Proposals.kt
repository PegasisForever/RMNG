package dev.rmng.watch.wear.talk

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** What a proposal does when it runs. */
enum class ProposalKind {
    /** Presses the option's number in an AskUserQuestion menu. */
    ANSWER,
    /** Presses Enter on a permission prompt, which takes its focused "Yes". */
    APPROVE,
    /** Types text into the session. */
    MESSAGE,
    /** Presses Escape. */
    INTERRUPT,
    /** Sends text to the clone's host agent. */
    HOST_TASK,
}

/** One action the model proposed and the operator has not run or dropped yet. */
data class Proposal(
    val id: String,
    val kind: ProposalKind,
    /** The tool call that made it, so a `toolCallCancellation` can drop it. */
    val callId: String,
    /** The session's [dev.rmng.watch.shared.VoiceState.key] when it was made. */
    val stateKey: String,
    val createdAtMs: Long,
    /** The facts of the effect, for the model to say in its own words. */
    val effect: String,
    /** The exact action, for the card on the watch. */
    val card: String,
    val option: Int? = null,
    val text: String? = null,
    val interrupt: Boolean = false,
    /** Only a tap or double pinch on the card may run it. */
    val tapOnly: Boolean = false,
)

/**
 * The proposal state machine of a Talk call. Pure: the clock is given, and nothing here
 * touches the network or the screen. Thread safe, because transcripts and playback marks
 * arrive from the audio and socket threads while a tool call waits.
 *
 * Only the newest proposal can run. A new one replaces it, and a cancellation by id, by the
 * tool call that made it, or by age (over [MAX_AGE_MS]) drops it. The operator's agreement
 * counts only from input transcription that arrived after the model's audio finished playing
 * following the proposal, so a yes said over the read-back, or meant for an earlier
 * proposal, never counts. A read tool call after that ([restartWindow]) starts the window over:
 * the conversation moved on, so only the reply to the model's next question counts.
 */
class Proposals(private val clock: () -> Long) {
    private var current: Proposal? = null
    private var next = 1
    /** When the model's playback last drained, after the current proposal was made. */
    private var listeningFrom: Long? = null
    /** Final input transcription pieces since [listeningFrom]. */
    private val heard = StringBuilder()
    private val version = MutableStateFlow(0)
    private val _card = MutableStateFlow<Proposal?>(null)

    /** The proposal the card shows, or null. */
    val card: StateFlow<Proposal?> = _card.asStateFlow()

    /** Makes [build] the current proposal with a fresh id, replacing any other. */
    @Synchronized
    fun propose(build: (id: String, now: Long) -> Proposal): Proposal {
        val p = build("p${next++}", clock())
        current = p
        listeningFrom = null
        heard.setLength(0)
        publish()
        return p
    }

    /** The current proposal when it is [id], not over [MAX_AGE_MS] old. Drops a stale one. */
    @Synchronized
    fun live(id: String): Proposal? {
        val p = current ?: return null
        if (clock() - p.createdAtMs > MAX_AGE_MS) {
            drop()
            return null
        }
        return p.takeIf { it.id == id }
    }

    /**
     * Claims proposal [id] to run it: returns it and drops it, when it is the current one and not
     * over [MAX_AGE_MS] old. Only one caller gets it, so a tap and a spoken yes cannot both run it.
     */
    @Synchronized
    fun take(id: String): Proposal? {
        val p = live(id) ?: return null
        drop()
        return p
    }

    @Synchronized
    fun cancel(id: String): Boolean {
        if (current?.id != id) return false
        drop()
        return true
    }

    /** Drops the proposal a cancelled tool call made. The server cancels calls on barge-in. */
    @Synchronized
    fun cancelCalls(callIds: Collection<String>) {
        if (current?.callId in callIds) drop()
    }

    /** The proposal ran, or the call ended. */
    @Synchronized
    fun clear() = drop()

    /** The model's audio finished playing. Opens the window for agreement to the proposal. */
    @Synchronized
    fun onPlaybackDone() {
        if (current != null && listeningFrom == null) {
            listeningFrom = clock()
            heard.setLength(0)
            publish()
        }
    }

    /**
     * The model read the session again after the window opened: what the operator said so far
     * answered something else. The window opens again when the model's next audio plays out.
     */
    @Synchronized
    fun restartWindow() {
        if (current == null || listeningFrom == null) return
        listeningFrom = null
        heard.setLength(0)
        publish()
    }

    /**
     * A final piece of input transcription. Text the watch itself sent (tagged `[watch]`,
     * `[update]` or `[host agent replied]`) never counts.
     */
    @Synchronized
    fun onInputTranscript(text: String) {
        if (listeningFrom == null || Affirmation.fromWatch(text)) return
        if (heard.isNotEmpty()) heard.append(' ')
        heard.append(text.trim())
        publish()
    }

    /** What the operator said since the window opened, as one string. */
    @Synchronized
    fun heardSinceProposal(): String = heard.toString()

    /** True while the window for agreement is open. */
    @Synchronized
    fun listening(): Boolean = listeningFrom != null

    /** Increments on every transcript and state change, for waiting on one. */
    val changes: StateFlow<Int> = version.asStateFlow()

    /**
     * The operator's verdict on proposal [id]: waits up to [waitMs] for transcription when none
     * has arrived yet, because transcription is not ordered with the other server messages.
     */
    suspend fun agreement(id: String, waitMs: Long = TRANSCRIPT_WAIT_MS): Affirmation.Verdict {
        val p = live(id) ?: return Affirmation.Verdict.NONE
        if (heardSinceProposal().isBlank()) {
            val seen = version.value
            withTimeoutOrNull(waitMs) { version.first { it != seen && heardSinceProposal().isNotBlank() } }
        }
        return Affirmation.verdict(heardSinceProposal(), p.option)
    }

    private fun drop() {
        current = null
        listeningFrom = null
        heard.setLength(0)
        publish()
    }

    private fun publish() {
        _card.value = current
        version.value = version.value + 1
    }

    companion object {
        /** A proposal older than this cannot run. */
        const val MAX_AGE_MS = 60_000L
        /** How long `confirm_action` waits for a transcript that has not arrived. */
        const val TRANSCRIPT_WAIT_MS = 1_500L
    }
}

/**
 * Whether what the operator said agrees to a proposal. A cheap word match on Gemini's own
 * transcription, so it costs the watch nothing and does not trust the model's judgment.
 *
 * Agreement needs at least one affirmative word or phrase, said naturally: "yes", "yeah do
 * that", "sure, go with two", "sounds good", "go ahead". "Please", "right" and "fine" count only
 * inside a phrase such as "please do" or "that's fine", since they often start a request
 * ("please explain option two"). Any negation or hedge makes it no:
 * "yes, wait", "no, yes", "yes but only this time", "I guess", "hmm", or a question. For an
 * answer, naming an option number other than the proposed one makes it no too.
 */
object Affirmation {
    enum class Verdict { YES, NO, NONE }

    private val WATCH_TAGS = listOf("[watch]", "[update]", "[host agent replied]")
    private val NON_WORD = Regex("[^a-z0-9' ]")
    private val SPACES = Regex("\\s+")

    private val YES_WORDS = setOf(
        "yes", "yeah", "yea", "yep", "yup", "ya", "yah", "sure", "ok", "okay", "okey", "alright",
        "correct", "affirmative", "absolutely", "definitely", "certainly", "confirm",
        "confirmed", "approve", "approved", "proceed", "perfect", "exactly", "agreed",
    )
    private val YES_PHRASES = listOf(
        "do it", "do that", "go ahead", "go for it", "go with", "send it", "send that", "sounds good",
        "sounds right", "that's right", "thats right", "that's it", "please do", "let's do it",
        "lets do it", "uh huh", "mm hmm", "of course", "all right", "works for me", "that works",
        "make it so", "ship it", "pick that", "pick it", "go on", "that's fine", "thats fine",
        "fine by me",
    )
    private val NO_WORDS = setOf(
        "no", "nope", "nah", "not", "don't", "dont", "stop", "wait", "cancel", "never",
        "nevermind", "but", "maybe", "perhaps", "hmm", "hm", "actually", "instead", "rather",
        "unless", "except", "hold", "later", "undo", "abort", "wrong", "isn't", "wouldn't",
        "shouldn't", "can't", "cannot", "won't", "mistake", "unsure", "probably", "or",
    )
    private val NO_PHRASES = listOf("hold on", "hang on", "one sec", "one second", "not sure", "i guess", "i think", "don't know", "no idea")
    private val NUMBERS = mapOf(
        "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9,
        "first" to 1, "second" to 2, "third" to 3, "fourth" to 4, "fifth" to 5,
    )

    /** Text the watch sent the model, which is never the operator's words. */
    fun fromWatch(text: String): Boolean {
        val t = text.trimStart().lowercase()
        return WATCH_TAGS.any { t.startsWith(it) }
    }

    /** The verdict on [heard]. [option] is the proposed menu option, for an answer. */
    fun verdict(heard: String, option: Int? = null): Verdict {
        if (heard.isBlank() || fromWatch(heard)) return Verdict.NONE
        if ('?' in heard) return Verdict.NO
        val norm = " " + heard.lowercase()
            .replace('’', '\'')
            .replace(NON_WORD, " ")
            .replace(SPACES, " ")
            .trim() + " "
        val words = norm.trim().split(' ').filter { it.isNotEmpty() }
        if (words.any { it in NO_WORDS } || NO_PHRASES.any { " $it " in norm }) return Verdict.NO
        if (option != null) {
            val named = words.mapNotNull { it.toIntOrNull() ?: NUMBERS[it] }
            if (named.isNotEmpty() && option !in named) return Verdict.NO
        }
        val yes = words.any { it in YES_WORDS } || YES_PHRASES.any { " $it " in norm }
        return if (yes) Verdict.YES else Verdict.NONE
    }
}
