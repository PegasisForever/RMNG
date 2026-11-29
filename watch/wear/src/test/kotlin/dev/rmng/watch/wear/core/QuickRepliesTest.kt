package dev.rmng.watch.wear.core

import org.junit.Assert.assertEquals
import org.junit.Test

class QuickRepliesTest {
    @Test fun nothingStoredGivesTheDefaults() {
        assertEquals(QuickReplies.DEFAULTS, QuickReplies.decode(null))
        assertEquals("continue", QuickReplies.DEFAULTS.first())
        assertEquals(4, QuickReplies.DEFAULTS.size)
    }

    @Test fun malformedJsonGivesTheDefaults() {
        assertEquals(QuickReplies.DEFAULTS, QuickReplies.decode("not json"))
        assertEquals(QuickReplies.DEFAULTS, QuickReplies.decode("{\"a\":1}"))
    }

    @Test fun anEmptyStoredListStaysEmpty() {
        assertEquals(emptyList<String>(), QuickReplies.decode("[]"))
    }

    @Test fun roundTrip() {
        val list = listOf("ship it", "run the tests again")
        assertEquals(list, QuickReplies.decode(QuickReplies.encode(list)))
    }

    @Test fun cleanTrimsDropsBlanksAndDuplicatesAndCaps() {
        val raw = listOf("  yes  ", "", "   ", "yes", "no") + List(20) { "r$it" }
        val clean = QuickReplies.clean(raw)
        assertEquals(listOf("yes", "no"), clean.take(2))
        assertEquals(QuickReplies.MAX_COUNT, clean.size)
        assertEquals(QuickReplies.MAX_LENGTH, QuickReplies.clean(listOf("x".repeat(500))).single().length)
    }

    @Test fun addAppends() {
        assertEquals(listOf("a", "b", "c"), QuickReplies.add(listOf("a", "b"), " c "))
        assertEquals(listOf("a", "b"), QuickReplies.add(listOf("a", "b"), "a"))
    }

    @Test fun replaceEditsOrRemovesOnBlank() {
        assertEquals(listOf("a", "x", "c"), QuickReplies.replace(listOf("a", "b", "c"), 1, "x"))
        assertEquals(listOf("a", "c"), QuickReplies.replace(listOf("a", "b", "c"), 1, "  "))
        assertEquals(listOf("a", "b"), QuickReplies.replace(listOf("a", "b"), 5, "x"))
    }

    @Test fun removeAndMoveUp() {
        assertEquals(listOf("b", "c"), QuickReplies.remove(listOf("a", "b", "c"), 0))
        assertEquals(listOf("b", "a", "c"), QuickReplies.moveUp(listOf("a", "b", "c"), 1))
        assertEquals(listOf("a", "b", "c"), QuickReplies.moveUp(listOf("a", "b", "c"), 0))
        assertEquals(listOf("a", "b", "c"), QuickReplies.moveUp(listOf("a", "b", "c"), 3))
    }
}
