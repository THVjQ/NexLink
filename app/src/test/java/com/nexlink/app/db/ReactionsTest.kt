package com.nexlink.app.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReactionsTest {

    @Test fun payloadRoundTrips() {
        val p = Reactions.payload("👍", "see you at 5")
        val r = Reactions.parse(p)!!
        assertEquals("👍", r.emoji)
        assertEquals(Reactions.ref("see you at 5"), r.ref)
        assertTrue(r.human.startsWith("Reacted 👍 to “see you at 5”"))
    }

    @Test fun multiCodepointEmojiSurvives() {
        assertEquals("❤️", Reactions.parse(Reactions.payload("❤️", "hi"))!!.emoji)
    }

    @Test fun removalHasNoEmoji() {
        val r = Reactions.parse(Reactions.payload(null, "hi"))!!
        assertNull(r.emoji)
        assertEquals(Reactions.ref("hi"), r.ref)
    }

    @Test fun ordinaryTextIsNotAReaction() {
        assertNull(Reactions.parse("Reacted 👍 to “hi”"))
        assertNull(Reactions.parse("nxr1:abc:👍"))
        assertNull(Reactions.parse(""))
    }

    @Test fun refIgnoresSurroundingWhitespaceOnly() {
        assertEquals(Reactions.ref("hello"), Reactions.ref("  hello\n"))
        assertTrue(Reactions.ref("hello") != Reactions.ref("Hello"))
    }

    @Test fun longTargetIsTrimmedInReadablePart() {
        val r = Reactions.parse(Reactions.payload("😂", "a".repeat(200)))!!
        assertTrue(r.human.length < 60)
        assertEquals(Reactions.ref("a".repeat(200)), r.ref)
    }

    @Test fun assignPicksNewestMatchingMessageBeforeTheReaction() {
        val e = Reactions.Entry(Reactions.ref("ok"), mine = null, theirs = "👍", at = 10_000_000L)
        val msgs = listOf(
            Triple(1L, 1_000L, "ok"),
            Triple(2L, 5_000_000L, "ok"),            // newest "ok" before the reaction
            Triple(3L, 9_000_000L, "something else"),
            Triple(4L, 20_000_000L, "ok"),           // sent after the reaction: not it
        )
        val out = Reactions.assign(mapOf(e.ref to e), msgs)
        assertEquals(setOf(2L), out.keys)
    }

    @Test fun labelMergesSameEmoji() {
        assertEquals("👍 2", Reactions.label(Reactions.Entry("r", "👍", "👍", 0)))
        assertEquals("❤️ 👍", Reactions.label(Reactions.Entry("r", "👍", "❤️", 0)))
        assertNull(Reactions.label(Reactions.Entry("r", null, null, 0)))
    }
}
