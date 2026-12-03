package dev.rmng.watch.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The one JSON configuration for every server payload. Unknown keys are skipped, an unknown
 * enum value or a null in a field with a default falls back to that default, and nulls are
 * left out when encoding.
 */
val RmngJson: Json = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    explicitNulls = false
    encodeDefaults = true
}

// ---------------------------------------------------------------------------------------------
// Watch summary: GET /api/watch and the default event of GET /api/watch/events.
// ---------------------------------------------------------------------------------------------

@Serializable
data class WatchSummary(
    val v: Int = 1,
    val selected: String? = null,
    /** Clone ids that want the operator, with the same filter as the browser notifications. */
    val attention: List<String> = emptyList(),
    /** Archived clones are left out. Attention first, then working, then the rest. */
    val clones: List<CloneRow> = emptyList(),
    val accounts: List<AccountRow> = emptyList(),
    /** Running operations only. */
    val ops: List<OpRow> = emptyList(),
) {
    fun clone(id: String): CloneRow? = clones.firstOrNull { it.id == id }

    /** The attention clones in [attention] order, skipping ids missing from [clones]. */
    fun attentionClones(): List<CloneRow> = attention.mapNotNull { clone(it) }

    fun counts(): FleetCounts = FleetCounts(
        attention = attention.size,
        working = clones.count { it.state == CloneState.WORKING },
        idle = clones.count { it.state == CloneState.IDLE || it.state == CloneState.UNKNOWN },
        offline = clones.count { it.state == CloneState.OFFLINE },
    )
}

/** Header, tile and complication counts. `idle` includes clones with no reading (`unknown`). */
data class FleetCounts(val attention: Int, val working: Int, val idle: Int, val offline: Int)

@Serializable
enum class CloneState {
    @SerialName("working") WORKING,
    @SerialName("idle") IDLE,
    @SerialName("offline") OFFLINE,
    @SerialName("unknown") UNKNOWN,
}

@Serializable
data class CloneRow(
    val id: String,
    /** `displayName ?? id`, cut to 48 chars by the server. */
    val title: String = "",
    val state: CloneState = CloneState.UNKNOWN,
    val unread: Boolean = false,
    val muted: Boolean = false,
    val parent: String? = null,
    val headless: Boolean = false,
    val ticket: String? = null,
    val host: HostAgentState = HostAgentState(),
    /** Session counts from the per-clone session snapshot. Null while the server has none. */
    val sessions: SessionCounts? = null,
) {
    val displayTitle: String get() = title.ifBlank { id }
}

/** The host agent (pi-web assistant) chat state of one clone. */
@Serializable
data class HostAgentState(
    val busy: Boolean = false,
    val activity: String? = null,
)

@Serializable
data class SessionCounts(
    val busy: Int = 0,
    val waiting: Int = 0,
    val idle: Int = 0,
)

@Serializable
enum class Provider {
    @SerialName("claude") CLAUDE,
    @SerialName("codex") CODEX,
    @SerialName("unknown") UNKNOWN,
}

/** One account row of the watch summary. Percentages are 0 to 100. */
@Serializable
data class AccountRow(
    val id: String,
    val provider: Provider = Provider.UNKNOWN,
    /** The email local part. */
    val label: String = "",
    val assignable: Boolean = true,
    val d7: Double? = null,
    /** ISO 8601 time. */
    val d7ResetsAt: String? = null,
    val h5: Double? = null,
    val fable: Double? = null,
    val resets: Int = 0,
)

@Serializable
data class OpRow(
    val id: String,
    val kind: String = "",
    val target: String = "",
    val pct: Double = 0.0,
    val status: String = "",
)

/** The named `attention` event of GET /api/watch/events. */
@Serializable
data class AttentionEvent(
    val id: String,
    val title: String = "",
    val offline: Boolean = false,
    /** Epoch ms. */
    val at: Long = 0,
    val lastSaid: String? = null,
)

/**
 * The named `brief` event of GET /api/watch/events: a one-line summary of an [AttentionEvent]'s
 * `lastSaid`, short enough for a watch. It follows that event, matched by [id] and [at], when the
 * server's judge model is set up and `lastSaid` is over 140 characters.
 */
@Serializable
data class AttentionBrief(
    val id: String,
    /** The `at` of the attention event this summarizes. */
    val at: Long = 0,
    val brief: String,
)

// ---------------------------------------------------------------------------------------------
// Agent sessions: GET /api/hosts/:id/sessions and friends.
// ---------------------------------------------------------------------------------------------

@Serializable
enum class Agent {
    @SerialName("claude") CLAUDE,
    @SerialName("codex") CODEX,
    @SerialName("cursor") CURSOR,
    @SerialName("unknown") UNKNOWN,
}

@Serializable
enum class SessionStatus {
    @SerialName("busy") BUSY,
    @SerialName("idle") IDLE,
    @SerialName("waiting") WAITING,
    @SerialName("shell") SHELL,
    @SerialName("unknown") UNKNOWN,
}

/** How POST .../message delivers text to a session. */
@Serializable
enum class SendVia {
    @SerialName("socket") SOCKET,
    @SerialName("tmux") TMUX,
}

@Serializable
data class AgentSession(
    /** Claude sessionId, Codex rollout uuid or Cursor conversation id. */
    val id: String,
    val agent: Agent = Agent.UNKNOWN,
    /** Registry name. */
    val name: String? = null,
    /** Newest ai-title in the transcript. */
    val title: String? = null,
    val cwd: String? = null,
    val entrypoint: String? = null,
    val status: SessionStatus = SessionStatus.UNKNOWN,
    /** "permission prompt", "input needed" or "dialog open". */
    val waitingFor: String? = null,
    /** Epoch ms of the last status change. */
    val since: Long? = null,
    /** Epoch ms. */
    val startedAt: Long? = null,
    /** Last assistant text, at most 700 chars. */
    val lastSaid: String? = null,
    val tool: ToolInFlight? = null,
    val pending: PendingTool? = null,
    val permissionMode: String? = null,
    /** Null when the session is read only. */
    val send: SendVia? = null,
    /** True when a tmux pane is known, so key presses work. */
    val keys: Boolean = false,
    val tmux: String? = null,
) {
    val canSend: Boolean get() = send != null
    val displayTitle: String get() = title?.takeIf { it.isNotBlank() } ?: name?.takeIf { it.isNotBlank() } ?: id.take(8)
}

@Serializable
data class ToolInFlight(
    val name: String,
    val input: String? = null,
    val runningForSeconds: Long? = null,
)

@Serializable
data class PendingTool(
    val tool: String,
    val input: String? = null,
    /** The call's whole input JSON, at most 16 KB. Only GET /api/hosts/:id/sessions/:sid sets it. */
    val full: String? = null,
)

@Serializable
enum class RecKind {
    @SerialName("user") USER,
    @SerialName("assistant") ASSISTANT,
    @SerialName("tool") TOOL,
    @SerialName("result") RESULT,
    @SerialName("title") TITLE,
    @SerialName("compact") COMPACT,
    @SerialName("unknown") UNKNOWN,
}

/** One transcript record of a session's live tail. */
@Serializable
data class Rec(
    val k: RecKind = RecKind.UNKNOWN,
    /** Epoch seconds. */
    val t: Long = 0,
    /** Text, clipped to 280 chars (4000 with full=1) with "…" when clipped. */
    val x: String = "",
    /** Tool name for k=tool. */
    val tool: String? = null,
    /** Sidechain (subagent) record. */
    val sc: Boolean = false,
    /** Subagent label. */
    val a: String? = null,
    /** A prompt the operator typed. */
    val op: Boolean = false,
)

@Serializable
data class SessionsResponse(val sessions: List<AgentSession> = emptyList())

/** GET /api/hosts/:id/sessions/:sid and the default event of its /events stream. */
@Serializable
data class SessionDetail(
    val session: AgentSession,
    val records: List<Rec> = emptyList(),
)

/** Reply of POST /api/hosts/:id/sessions/:sid/message. */
@Serializable
data class SendResult(
    val ok: Boolean = false,
    val via: SendVia? = null,
)

// ---------------------------------------------------------------------------------------------
// Host agent chat: GET /api/chat/:id and its /events stream.
// ---------------------------------------------------------------------------------------------

@Serializable
enum class ChatRole {
    @SerialName("user") USER,
    @SerialName("assistant") ASSISTANT,
    @SerialName("unknown") UNKNOWN,
}

@Serializable
data class ChatSnapshot(
    val busy: Boolean = false,
    /** "⚙ <tool>: <arg>" or interim assistant text, at most 200 chars, only while busy. */
    val activity: String? = null,
    val messages: List<ChatMessage> = emptyList(),
    val scheduled: List<ScheduledMessage> = emptyList(),
)

@Serializable
data class ChatMessage(
    /** Unechoed sends have ids "pending-<n>" or "queued-<n>". */
    val id: String,
    val role: ChatRole = ChatRole.UNKNOWN,
    val text: String = "",
    /** Epoch ms. */
    val ts: Long = 0,
)

@Serializable
data class ScheduledMessage(
    val id: String,
    val text: String = "",
    /** Epoch ms. */
    val at: Long = 0,
    /** Epoch ms. */
    val createdAt: Long = 0,
)

// ---------------------------------------------------------------------------------------------
// Account usage: the slice of ControlState.claudeAccounts (both providers) the watch reads.
// ---------------------------------------------------------------------------------------------

@Serializable
data class UsageWindow(
    /** 0 to 100. */
    val pct: Double = 0.0,
    /** ISO 8601 time. */
    val resetsAt: String? = null,
)

@Serializable
data class ClaudeSpend(
    val usedCents: Long = 0,
    val limitCents: Long? = null,
    val pct: Double = 0.0,
    val currency: String = "",
    val resetsAt: String? = null,
)

@Serializable
data class ClaudeUsage(
    val id: String,
    val email: String = "",
    val provider: Provider = Provider.CLAUDE,
    val active: Boolean = false,
    val assignable: Boolean = true,
    val error: String? = null,
    val stale: Boolean = false,
    /** Epoch ms. */
    val lastUpdated: Long = 0,
    val fiveHour: UsageWindow? = null,
    val sevenDay: UsageWindow? = null,
    val fable: UsageWindow? = null,
    val spend: ClaudeSpend? = null,
    val resetCredits: Int? = null,
    val resetDetail: String? = null,
) {
    /** The watch summary row for this account, the same projection the server makes. */
    fun toAccountRow(): AccountRow = AccountRow(
        id = id,
        provider = provider,
        label = email.substringBefore('@'),
        assignable = assignable,
        d7 = sevenDay?.pct,
        d7ResetsAt = sevenDay?.resetsAt,
        h5 = fiveHour?.pct,
        fable = fable?.pct,
        resets = resetCredits ?: 0,
    )
}
