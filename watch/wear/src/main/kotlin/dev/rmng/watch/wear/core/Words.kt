package dev.rmng.watch.wear.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Word spans of a text: the runs of non-space characters, in order. */
object Words {
    fun spans(text: String): List<IntRange> {
        val out = ArrayList<IntRange>()
        var start = -1
        for (i in text.indices) {
            val space = text[i].isWhitespace()
            if (!space && start < 0) start = i
            if (space && start >= 0) {
                out += start until i
                start = -1
            }
        }
        if (start >= 0) out += start until text.length
        return out
    }

    /** The index of the word that holds [offset], or the next word after it. -1 past the end. */
    fun at(spans: List<IntRange>, offset: Int): Int {
        for ((i, r) in spans.withIndex()) if (offset <= r.last) return i
        return -1
    }

    /** A word cut down to its letters and digits, lower case, for matching. */
    fun norm(word: String): String = buildString(word.length) { for (c in word) if (c.isLetterOrDigit()) append(c.lowercaseChar()) }
}

/**
 * Maps the words TextToSpeech says to the words the screen shows. The spoken text is the shown
 * text with Markdown taken out ([SpeechText]), so most words match one to one and some (code
 * blocks, links) have no counterpart.
 */
object Karaoke {
    private const val LOOKAHEAD = 12

    /** For each spoken word, the index of the shown word it reads, or -1. */
    fun align(shown: String, spoken: String): IntArray {
        // A Markdown link reads as its label: "[the PR](url)" is said "the PR".
        val a = Words.spans(shown).map { Words.norm(shown.substring(it).substringBefore("](")) }
        val b = Words.spans(spoken).map { Words.norm(spoken.substring(it)) }
        val out = IntArray(b.size) { -1 }
        var j = 0
        for (i in b.indices) {
            val w = b[i]
            if (w.isEmpty()) continue
            val end = min(a.size, j + LOOKAHEAD)
            val k = (j until end).firstOrNull { a[it] == w } ?: continue
            out[i] = k
            j = k + 1
        }
        return out
    }

    /**
     * The shown word being spoken when TextToSpeech reports the range starting at [spokenOffset].
     * A spoken word with no counterpart keeps the last matched word lit.
     */
    fun shownWord(map: IntArray, spokenSpans: List<IntRange>, spokenOffset: Int): Int {
        val i = Words.at(spokenSpans, spokenOffset)
        if (i < 0) return -1
        for (k in i downTo 0) if (map[k] >= 0) return map[k]
        return -1
    }
}

/**
 * The timing of the typewriter that reveals new assistant text: whole words, in reading order,
 * the whole block in about [TARGET_MS]. Short blocks keep the mockup's 34 ms between words.
 */
data class RevealPlan(val count: Int, val staggerMs: Float, val fadeMs: Int) {
    /** When the last word is fully shown. */
    val totalMs: Int get() = if (count == 0) 0 else ((count - 1) * staggerMs).roundToInt() + fadeMs

    /** How far word [i] is shown at [t] ms, 0 to 1 (linear: the caller eases it). */
    fun progress(i: Int, t: Float): Float = ((t - i * staggerMs) / fadeMs).coerceIn(0f, 1f)

    /** The first word not yet fully shown at [t], [count] when all are. */
    fun settled(t: Float): Int = when {
        t >= totalMs -> count
        t < fadeMs || staggerMs <= 0f -> 0
        else -> max(0, ((t - fadeMs) / staggerMs).toInt() + 1).coerceAtMost(count)
    }

    companion object {
        const val TARGET_MS = 400
        const val WORD_MS = 34f
        const val FADE_MS = 220

        fun of(words: Int): RevealPlan {
            if (words <= 1) return RevealPlan(words, 0f, FADE_MS)
            val stagger = min(WORD_MS, TARGET_MS.toFloat() / words)
            // Fewer words in flight at once on long blocks: each one fades faster.
            val fade = (stagger * 6).roundToInt().coerceIn(70, FADE_MS)
            return RevealPlan(words, stagger, fade)
        }
    }
}
