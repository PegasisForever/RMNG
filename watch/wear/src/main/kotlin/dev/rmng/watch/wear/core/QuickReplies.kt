package dev.rmng.watch.wear.core

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * The quick replies list, stored as a JSON array of strings. Every function returns a cleaned
 * list: trimmed, no blanks, no duplicates, at most [MAX_COUNT] entries of [MAX_LENGTH] chars.
 */
object QuickReplies {
    val DEFAULTS = listOf("continue", "yes, go ahead", "looks good, commit and push", "stop and summarize")

    const val MAX_COUNT = 12
    const val MAX_LENGTH = 200

    private val serializer = ListSerializer(String.serializer())

    /** The stored list, or [DEFAULTS] when nothing is stored or the value does not parse. */
    fun decode(raw: String?): List<String> {
        if (raw == null) return DEFAULTS
        val list = runCatching { Json.decodeFromString(serializer, raw) }.getOrNull() ?: return DEFAULTS
        return clean(list)
    }

    fun encode(list: List<String>): String = Json.encodeToString(serializer, clean(list))

    fun clean(list: List<String>): List<String> =
        list.map { it.trim().take(MAX_LENGTH) }.filter { it.isNotEmpty() }.distinct().take(MAX_COUNT)

    fun add(list: List<String>, text: String): List<String> = clean(list + text)

    /** Replaces the entry at [index]. A blank [text] removes it. */
    fun replace(list: List<String>, index: Int, text: String): List<String> {
        if (index !in list.indices) return clean(list)
        if (text.isBlank()) return remove(list, index)
        return clean(list.toMutableList().also { it[index] = text })
    }

    fun remove(list: List<String>, index: Int): List<String> =
        clean(list.filterIndexed { i, _ -> i != index })

    /** Swaps the entry at [index] with the one above it. */
    fun moveUp(list: List<String>, index: Int): List<String> {
        if (index <= 0 || index >= list.size) return clean(list)
        val out = list.toMutableList()
        out[index - 1] = list[index]
        out[index] = list[index - 1]
        return clean(out)
    }
}
