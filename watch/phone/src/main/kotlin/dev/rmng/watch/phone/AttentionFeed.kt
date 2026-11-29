package dev.rmng.watch.phone

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.rmng.watch.shared.Agent
import dev.rmng.watch.shared.AgentSession
import dev.rmng.watch.shared.AttentionEvent
import dev.rmng.watch.shared.RmngJson
import dev.rmng.watch.shared.SessionStatus
import dev.rmng.watch.shared.rmngDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/** One row of the settings screen's "Recent attention" feed. */
@Serializable
data class FeedItem(
    val clone: String,
    val title: String,
    /** The agent's last words, or null when the event had none. */
    val text: String? = null,
    /** Epoch ms of the attention edge. */
    val at: Long,
    val agent: Agent? = null,
    val offline: Boolean = false,
) {
    /** Stable across recompositions and restarts: a new edge of the same clone is a new key. */
    val key: String get() = "$clone@$at"

    companion object {
        fun of(event: AttentionEvent, agent: Agent?, now: Long = System.currentTimeMillis()): FeedItem = FeedItem(
            clone = event.id,
            title = AttentionText.cloneName(event.id, event.title),
            text = event.lastSaid?.trim()?.takeIf { it.isNotEmpty() },
            at = event.at.takeIf { it > 0 } ?: now,
            agent = agent?.takeIf { it != Agent.UNKNOWN },
            offline = event.offline,
        )

        /** The newest edge per clone, newest first, at most [max]. */
        fun add(items: List<FeedItem>, item: FeedItem, max: Int = MAX): List<FeedItem> =
            (items.filter { it.clone != item.clone } + item).sortedByDescending { it.at }.take(max)

        const val MAX = 8
    }
}

/** The feed, kept in the app's DataStore so it survives the service and the process. */
class FeedStore(context: Context) {
    private val store = context.applicationContext.rmngDataStore

    val items: Flow<List<FeedItem>> = store.data.map { decode(it[FEED]) }.distinctUntilChanged()

    suspend fun add(item: FeedItem) {
        store.edit { it[FEED] = encode(FeedItem.add(decode(it[FEED]), item)) }
    }

    companion object {
        private val FEED = stringPreferencesKey("phone.feed")
        private val serializer = ListSerializer(FeedItem.serializer())

        fun decode(json: String?): List<FeedItem> =
            json?.let { runCatching { RmngJson.decodeFromString(serializer, it) }.getOrNull() } ?: emptyList()

        fun encode(items: List<FeedItem>): String = RmngJson.encodeToString(serializer, items)
    }
}

/**
 * The session that most likely raised a clone's attention: the one whose agent mark goes on
 * the notification, and whose last words fill a notification posted on reconnect.
 */
object AgentPick {
    /**
     * A session that stopped (idle or waiting) wins over a busy one, and a busy one over one
     * with no reading. Within a status the newest status change wins, then the newest start.
     * Shell sessions have no agent and never count.
     */
    fun pick(sessions: List<AgentSession>): AgentSession? = sessions
        .filter { it.status != SessionStatus.SHELL }
        .sortedWith(
            compareBy<AgentSession> { rank(it.status) }
                .thenByDescending { it.since ?: Long.MIN_VALUE }
                .thenByDescending { it.startedAt ?: Long.MIN_VALUE },
        )
        .firstOrNull()

    private fun rank(status: SessionStatus): Int = when (status) {
        SessionStatus.IDLE, SessionStatus.WAITING -> 0
        SessionStatus.BUSY -> 1
        SessionStatus.UNKNOWN, SessionStatus.SHELL -> 2
    }
}
