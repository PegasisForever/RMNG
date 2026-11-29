package dev.rmng.watch.wear.core

/**
 * Turns agent text (Markdown) into text that reads well aloud: code blocks become "code
 * block", links keep their label, bare URLs become "link", and Markdown marks are dropped.
 */
object SpeechText {
    /** TextToSpeech refuses input over `getMaxSpeechInputLength()`, which is 4000. */
    const val MAX_CHARS = 3900

    private val fence = Regex("```[\\s\\S]*?(```|$)")
    private val link = Regex("\\[([^\\]]+)]\\([^)]*\\)")
    private val url = Regex("https?://\\S+")
    private val heading = Regex("(?m)^\\s{0,3}#{1,6}\\s+")
    private val bullet = Regex("(?m)^\\s*([-*+]|\\d+[.)])\\s+")
    private val quote = Regex("(?m)^\\s*>\\s?")
    private val emphasis = Regex("(\\*\\*|__|\\*|~~|`)")
    private val spaces = Regex("[ \\t]+")
    private val breaks = Regex("\\s*\\n\\s*")

    fun of(text: String): String {
        var t = fence.replace(text, " code block. ")
        t = link.replace(t) { it.groupValues[1] }
        t = url.replace(t, "link")
        t = heading.replace(t, "")
        t = bullet.replace(t, "")
        t = quote.replace(t, "")
        t = emphasis.replace(t, "")
        t = spaces.replace(t, " ")
        t = breaks.replace(t, "\n").trim()
        return if (t.length <= MAX_CHARS) t else t.take(MAX_CHARS).substringBeforeLast(' ') + "."
    }
}
