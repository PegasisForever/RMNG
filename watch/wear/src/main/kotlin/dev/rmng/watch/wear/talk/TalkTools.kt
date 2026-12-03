package dev.rmng.watch.wear.talk

import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.RmngApi
import dev.rmng.watch.shared.SendVia
import dev.rmng.watch.shared.VoiceReadKind
import dev.rmng.watch.shared.VoiceSession
import dev.rmng.watch.shared.VoiceState
import dev.rmng.watch.wear.core.SendFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** Shows a proposal's countdown on the watch. */
fun interface ConfirmUi {
    /** Fills the ring on [p]'s card over [ms] with Undo showing. True when it ran out, false on Undo. */
    suspend fun countdown(p: Proposal, ms: Long): Boolean
}

/**
 * Runs Gemini's tool calls for one Talk call, fixed to one clone and session: no tool takes a
 * clone or session id, so the model cannot reach another session.
 *
 * Reads go to `POST /api/voice/read`, which answers with text the server prepared. Actions go
 * through [Proposals]: a `propose_*` call makes a proposal and returns its facts, the model
 * checks with the operator in its own words, and `confirm_action` runs it only after these
 * checks, in order (design 7.2):
 *
 * 1. The proposal is the current one and under a minute old.
 * 2. A tap-only proposal (a destructive permission prompt) is refused on the spoken path.
 * 3. The operator's transcribed words since the model stopped talking agree ([Affirmation]).
 * 4. The screen is awake, not off or ambient.
 * 5. A fresh read of the session still has the state the proposal was made in.
 * 6. A 2-second countdown with Undo runs out. Every word heard after the agreement, also while
 *    step 5 read the session, must itself agree, and so must all of it with the proposed option.
 *    The proposal must still be current, and the server must not have cancelled the call.
 *
 * Then it claims the proposal ([Proposals.take]) and makes the one RMNG call. A timeout is
 * reported as unsure, as [SendFailure] does, and nothing is retried. A tap on the card
 * ([confirmByTap]) skips 2, 3 and 6. A spoken confirmation is refused while a tap runs.
 */
class TalkTools(
    private val api: RmngApi,
    private val clone: String,
    private val sid: String,
    private val call: VoiceSession,
    private val proposals: Proposals,
    /** True while the screen is interactive: not off, not ambient. */
    private val screenAwake: () -> Boolean,
    private val ui: ConfirmUi,
    private val onEnd: () -> Unit,
    /** True once the server cancelled tool call [callId] (`toolCallCancellation`). */
    private val cancelled: (callId: String) -> Boolean = { false },
) {
    /** A tap's confirmation runs. */
    @Volatile private var tapping = false

    /** One tool call's answer. Never throws, except to cancel. */
    suspend fun handle(c: FunctionCall): FunctionResponse = FunctionResponse(c.id, c.name, answer(c))

    private suspend fun answer(c: FunctionCall): JsonObject = try {
        when (c.name) {
            "get_session", "get_transcript", "get_host_chat" -> {
                // The conversation moved on: a yes said before this answered something else.
                proposals.restartWindow()
                readTool(c)
            }
            "propose_answer" -> propose(c, ProposalKind.ANSWER)
            "propose_approve" -> propose(c, ProposalKind.APPROVE)
            "propose_message" -> propose(c, ProposalKind.MESSAGE)
            "propose_interrupt" -> propose(c, ProposalKind.INTERRUPT)
            "propose_host_task" -> propose(c, ProposalKind.HOST_TASK)
            "confirm_action" -> confirm(c.id, c.str("proposal_id").orEmpty())
            "cancel_action" -> if (proposals.cancel(c.str("proposal_id").orEmpty())) ok() else refuse(NO_PROPOSAL)
            "end_conversation" -> {
                onEnd()
                ok()
            }
            else -> refuse("unknown tool ${c.name}")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        refuse(SendFailure.of(e).reason)
    }

    private suspend fun readTool(c: FunctionCall): JsonObject = when (c.name) {
        "get_transcript" -> read(VoiceReadKind.TRANSCRIPT, (c.int("count") ?: 10).coerceIn(1, 40), c.bool("include_tools") ?: false)
        "get_host_chat" -> read(VoiceReadKind.HOST_CHAT, (c.int("count") ?: 3).coerceIn(1, 10))
        else -> read(VoiceReadKind.SESSION)
    }

    private suspend fun read(kind: VoiceReadKind, count: Int? = null, includeTools: Boolean = false): JsonObject {
        val r = api.voiceRead(clone, sid, kind, count, includeTools)
        return buildJsonObject { put("result", r.text) }
    }

    private suspend fun state(): VoiceState = api.voiceRead(clone, sid, VoiceReadKind.SESSION).state

    // ---- proposals ----

    private suspend fun propose(c: FunctionCall, kind: ProposalKind): JsonObject {
        val st = state()
        val option = c.int("option")
        val text = c.str("text")?.trim().orEmpty()
        val interrupt = c.bool("interrupt") ?: false
        refusal(kind, st, option, c.str("label"), text, interrupt)?.let { return refuse(it) }
        val tapOnly = st.tapOnly && kind != ProposalKind.INTERRUPT
        val (effect, card) = describe(kind, st, option, text, interrupt)
        val p = proposals.propose { id, now ->
            Proposal(
                id = id, kind = kind, callId = c.id, stateKey = st.key, createdAtMs = now,
                effect = effect, card = card, option = option, text = text.ifEmpty { null },
                interrupt = interrupt, tapOnly = tapOnly,
            )
        }
        return buildJsonObject {
            put("proposal_id", p.id)
            put("effect", p.effect)
            if (st.destructive && kind != ProposalKind.INTERRUPT) put("destructive", true)
            if (tapOnly) put("tap_only", true)
            put("needs", if (tapOnly) "a tap on the watch's Confirm" else "a clear spoken yes to your question")
        }
    }

    /** Why [kind] cannot be proposed on a session in [st], or null when it can. */
    private fun refusal(kind: ProposalKind, st: VoiceState, option: Int?, label: String?, text: String, interrupt: Boolean): String? =
        when (kind) {
            ProposalKind.ANSWER -> when {
                st.agent != Agent.CLAUDE -> "picking a menu option works on Claude Code sessions only"
                !st.asksQuestion -> "the session is not showing a question menu now"
                !st.keys -> "this session has no terminal pane, so its menu cannot be answered from here"
                st.questionCount > 1 ->
                    "the menu has ${st.questionCount} questions, and Talk answers only a menu with one. The operator answers it " +
                        "with the number keys on the watch's session screen or at the desk"
                option == null || option < 1 || option > st.options.size ->
                    "there is no option ${option ?: "given"}. The options are: " + st.options.mapIndexed { i, o -> "${i + 1}. $o" }.joinToString(", ")
                label != null && !sameLabel(label, st.options[option - 1]) -> "option $option is ${st.options[option - 1]}, not $label"
                else -> null
            }
            ProposalKind.APPROVE -> when {
                st.agent != Agent.CLAUDE -> "allowing a prompt works on Claude Code sessions only"
                !st.asksPermission -> "the session is not showing a permission prompt now"
                !st.keys -> "this session has no terminal pane, so its prompt cannot be answered from here"
                else -> null
            }
            ProposalKind.MESSAGE -> when {
                text.isEmpty() -> "the message is empty"
                st.send == null -> "this session takes no messages"
                !interrupt && st.waiting && st.send != SendVia.SOCKET ->
                    "the session has a dialog open, and typed text would answer it. Propose it with interrupt true, which refuses the dialog first"
                else -> null
            }
            ProposalKind.INTERRUPT -> if (!st.keys) "this session has no terminal pane, so Escape cannot be pressed from here" else null
            ProposalKind.HOST_TASK -> if (text.isEmpty()) "the job is empty" else null
        }

    /** The effect for the model, and the card's exact text. */
    private fun describe(kind: ProposalKind, st: VoiceState, option: Int?, text: String, interrupt: Boolean): Pair<String, String> =
        when (kind) {
            ProposalKind.ANSWER -> {
                val label = st.options[option!! - 1]
                "Picks option $option, $label, for the question: ${st.question.orEmpty()}" to "Answer $option. $label"
            }
            ProposalKind.APPROVE -> {
                val what = "Allows the ${st.pendingTool} permission prompt once."
                (if (st.destructive) "$what The command is destructive." else what) to "Allow ${st.pendingTool}"
            }
            ProposalKind.MESSAGE -> {
                val side = when {
                    interrupt -> " It stops the agent first, which also refuses any open question or permission prompt."
                    st.waiting -> " The session gets it after its open dialog."
                    else -> ""
                }
                "Types this into the session: $text$side" to (if (interrupt) "Stop, then send: $text" else "Send: $text")
            }
            ProposalKind.INTERRUPT -> "Presses Escape: stops the agent, or refuses its open prompt." to "Press Escape"
            ProposalKind.HOST_TASK -> "Hands this job to the host agent: $text" to "Host agent: $text"
        }

    // ---- confirmation ----

    private suspend fun confirm(callId: String, id: String): JsonObject {
        val p = proposals.live(id) ?: return refuse(NO_PROPOSAL)
        if (p.tapOnly) return refuse(TAP_TO_APPROVE)
        if (tapping) return refuse(TAPPING)
        if (proposals.agreement(id) != Affirmation.Verdict.YES) return refuse(NO_SPOKEN_YES)
        // The yes as judged. Every later word is checked against it.
        val agreed = proposals.heardSinceProposal()
        if (Affirmation.verdict(agreed, p.option) != Affirmation.Verdict.YES) return refuse(NO_SPOKEN_YES)
        if (!screenAwake()) return refuse(RAISE_THE_WATCH)
        stale(p)?.let { return it }
        if (tapping) return refuse(TAPPING)
        if (objected(p, agreed) || !countdown(p, agreed) || objected(p, agreed) || cancelled(callId)) {
            // Gone already: replaced, cancelled, or run by a tap, which tells the model itself.
            return refuse(if (proposals.cancel(id)) UNDONE else NO_PROPOSAL)
        }
        val taken = proposals.take(id) ?: return refuse(NO_PROPOSAL)
        return run(taken)
    }

    /**
     * Runs proposal [id] from a tap or double pinch on its card: no spoken yes and no
     * countdown, as the design's "one element takes the pinch" rule. The caller tells the model
     * with [tapNote].
     */
    suspend fun confirmByTap(id: String): JsonObject = try {
        tapping = true
        val p = proposals.live(id)
        when {
            p == null -> refuse(NO_PROPOSAL)
            else -> stale(p) ?: proposals.take(id)?.let { run(it) } ?: refuse(NO_PROPOSAL)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        refuse(SendFailure.of(e).reason)
    } finally {
        tapping = false
    }

    /** The `[watch]` turn that tells the model what a tap ran. */
    fun tapNote(card: String, result: JsonObject): String = "[watch] The operator confirmed on the watch: $card. ${outcome(result)}"

    /** The `[watch]` turn that tells the model a confirmation the server cancelled had already run. */
    fun ranNote(card: String, result: JsonObject): String =
        "[watch] Your confirm_action call was cancelled, but the action had already run: $card. ${outcome(result)}"

    private fun outcome(result: JsonObject): String = when {
        result["ok"] != null -> "It went through."
        result["unsure"] != null -> "It may have gone through. Do not send it again."
        else -> "It did not run: ${(result["error"] as? JsonPrimitive)?.contentOrNull}"
    }

    /** The "question changed" answer when the session moved since [p] was made, else null. */
    private suspend fun stale(p: Proposal): JsonObject? {
        val fresh = api.voiceRead(clone, sid, VoiceReadKind.SESSION)
        val st = fresh.state
        val changed = when (p.kind) {
            ProposalKind.ANSWER, ProposalKind.APPROVE -> st.key != p.stateKey
            ProposalKind.MESSAGE -> !p.interrupt && st.waiting && st.send != SendVia.SOCKET
            ProposalKind.INTERRUPT, ProposalKind.HOST_TASK -> false
        }
        if (!changed) return null
        proposals.cancel(p.id)
        return buildJsonObject {
            put("error", QUESTION_CHANGED)
            put("now", fresh.text)
        }
    }

    /** The countdown, cut short by Undo, by the proposal going, or by [objected]. */
    private suspend fun countdown(p: Proposal, agreed: String): Boolean = coroutineScope {
        val ring = async { ui.countdown(p, COUNTDOWN_MS) }
        val speech = async {
            proposals.changes.first { objected(p, agreed) }
            false
        }
        val done = select {
            ring.onAwait { it }
            speech.onAwait { it }
        }
        ring.cancel()
        speech.cancel()
        done
    }

    /**
     * True when [p] is no longer current, or the operator said more than [agreed] and it is not
     * agreement: the new words alone, or all of them with the proposed option. A late piece of
     * the yes itself ("yeah", "do it") passes. Anything else, or naming another option, stops it.
     */
    private fun objected(p: Proposal, agreed: String): Boolean {
        if (proposals.live(p.id) == null) return true
        val now = proposals.heardSinceProposal()
        if (!now.startsWith(agreed)) return true
        if (now.length == agreed.length) return false
        return Affirmation.verdict(now.substring(agreed.length)) != Affirmation.Verdict.YES ||
            Affirmation.verdict(now, p.option) != Affirmation.Verdict.YES
    }

    /** The one RMNG call, for a proposal [Proposals.take] claimed: nothing is retried. */
    private suspend fun run(p: Proposal): JsonObject {
        return try {
            when (p.kind) {
                ProposalKind.ANSWER -> api.sendKeys(clone, sid, listOf(p.option.toString()))
                ProposalKind.APPROVE -> api.sendKeys(clone, sid, listOf("Enter"))
                ProposalKind.INTERRUPT -> api.sendKeys(clone, sid, listOf("Escape"))
                ProposalKind.MESSAGE -> {
                    val sent = api.sendToSession(clone, sid, call.messagePrefix + p.text.orEmpty(), now = p.interrupt)
                    return buildJsonObject {
                        put("ok", true)
                        sent.via?.let { put("via", it.name.lowercase()) }
                    }
                }
                ProposalKind.HOST_TASK -> api.sendChat(clone, call.hostTaskPrefix + p.text.orEmpty())
            }
            ok()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val f = SendFailure.of(e)
            buildJsonObject {
                if (f.unsure) {
                    put("unsure", true)
                    put("error", "It may have gone through: ${f.reason}. Do not send it again.")
                } else {
                    put("error", f.reason)
                }
            }
        }
    }

    private fun sameLabel(a: String, b: String) = a.trim().equals(b.trim(), ignoreCase = true)

    private fun ok() = buildJsonObject { put("ok", true) }
    private fun refuse(why: String) = buildJsonObject { put("error", why) }

    private fun FunctionCall.str(k: String) = (args[k] as? JsonPrimitive)?.contentOrNull
    private fun FunctionCall.int(k: String) = str(k)?.toDoubleOrNull()?.toInt()
    private fun FunctionCall.bool(k: String) = (args[k] as? JsonPrimitive)?.booleanOrNull

    companion object {
        /** Every tool the watch implements, for `POST /api/voice/session`. */
        val NAMES = listOf(
            "get_session", "get_transcript", "get_host_chat", "propose_answer", "propose_approve",
            "propose_message", "propose_interrupt", "propose_host_task", "confirm_action",
            "cancel_action", "end_conversation",
        )

        const val COUNTDOWN_MS = 2_000L

        // The answers the server's system instruction names. Keep them in step with it.
        const val NO_SPOKEN_YES = "no spoken confirmation heard"
        const val RAISE_THE_WATCH = "operator must raise the watch"
        const val TAP_TO_APPROVE = "tap to approve"
        const val QUESTION_CHANGED = "question changed"
        const val NO_PROPOSAL = "no such proposal: it was replaced, cancelled, or is over a minute old"
        const val UNDONE = "the operator stopped it on the watch, so nothing was sent"
        const val TAPPING = "the operator is confirming it with a tap on the watch. The watch tells you how it went"
    }
}
