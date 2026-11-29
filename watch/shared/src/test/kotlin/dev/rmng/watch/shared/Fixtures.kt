package dev.rmng.watch.shared

object Fixtures {
    fun text(name: String): String =
        checkNotNull(Fixtures::class.java.classLoader!!.getResource("fixtures/$name")) { "missing fixture $name" }
            .readText()

    /** The lines of an SSE fixture, the way a transport emits them. */
    fun sseLines(name: String): List<String> = text(name).split("\n").let {
        // A trailing "\n" leaves one empty string after the last terminator. Drop it.
        if (it.lastOrNull() == "") it.dropLast(1) else it
    }
}
