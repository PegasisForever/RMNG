package dev.rmng.watch.shared

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// ---------------------------------------------------------------------------------------------
// Talk: /api/voice/*. The server prepares every text the model reads. The watch forwards it.
// ---------------------------------------------------------------------------------------------

/** Reply of POST /api/voice/session: a Gemini Live token locked to one session's context. */
@Serializable
data class VoiceSession(
    /** Google's `auth_tokens/...` name. */
    val token: String,
    /** The constrained Live endpoint without the token. */
    val wsUrl: String,
    /** `models/<id>`, for the watch's own setup message. */
    val model: String,
    /** RFC 3339. */
    val expiresAt: String = "",
    /** RFC 3339. */
    val newSessionExpiresAt: String = "",
    /** The tools the token declares. */
    val tools: List<String> = emptyList(),
    /** Words for `inputAudioTranscription.customVocabulary`. */
    val vocabulary: List<String> = emptyList(),
    /** The first user turn, sent once the setup is complete. */
    val opening: String = "",
    /** Goes before every message Talk sends to the session. */
    val messagePrefix: String = "",
    /** Goes before every job Talk hands to the host agent. */
    val hostTaskPrefix: String = "",
    val state: VoiceState,
)

/** The facts a proposed action is checked against. */
@Serializable
data class VoiceState(
    val agent: Agent = Agent.UNKNOWN,
    val status: SessionStatus = SessionStatus.UNKNOWN,
    val waitingFor: String? = null,
    val pendingTool: String? = null,
    /** The first question an AskUserQuestion menu shows. */
    val question: String? = null,
    /** Its option labels in menu order. Key "1" picks the first. */
    val options: List<String> = emptyList(),
    /** How many questions the menu shows, one at a time. Talk answers only a menu with one. */
    val questionCount: Int = 0,
    val send: SendVia? = null,
    val keys: Boolean = false,
    /** The pending permission prompt runs a clearly destructive command. */
    val destructive: Boolean = false,
    /** Destructive, and only a tap or double pinch may run an action. */
    val tapOnly: Boolean = false,
    /** Changes whenever the session's question or status does. */
    val key: String = "",
) {
    val waiting: Boolean get() = status == SessionStatus.WAITING
    val asksQuestion: Boolean get() = waiting && pendingTool == ASK_TOOL
    val asksPermission: Boolean get() = waiting && pendingTool != null && pendingTool != ASK_TOOL

    companion object {
        const val ASK_TOOL = "AskUserQuestion"
    }
}

/** Which read POST /api/voice/read does. */
@Serializable
enum class VoiceReadKind {
    @SerialName("session") SESSION,
    @SerialName("transcript") TRANSCRIPT,
    @SerialName("host_chat") HOST_CHAT,
}

/** Reply of POST /api/voice/read: text for the model, and the session's state. */
@Serializable
data class VoiceRead(val text: String = "", val state: VoiceState)

/** One `note` of GET /api/voice/events. */
@Serializable
data class VoiceNote(
    /** Starts with `[update]` or `[host agent replied]`. */
    val text: String,
    /** Send as a turn the model answers, once neither side speaks. Else silent context. */
    val speak: Boolean = false,
)

/** One event of GET /api/voice/events. */
sealed interface VoiceEvent {
    data class Note(val note: VoiceNote) : VoiceEvent
    data object Ping : VoiceEvent
    /** The session ended. The server ends the stream after it. */
    data object Gone : VoiceEvent
}

/** Null for an event this client does not know, and for comments. Throws on bad JSON. */
fun SseEvent.toVoiceEvent(): VoiceEvent? = when (event) {
    "note" -> VoiceEvent.Note(RmngJson.decodeFromString(VoiceNote.serializer(), data))
    "ping" -> VoiceEvent.Ping
    "gone" -> VoiceEvent.Gone
    else -> null
}

fun Flow<SseEvent>.asVoiceEvents(): Flow<VoiceEvent> = mapNotNull { it.toVoiceEvent() }
