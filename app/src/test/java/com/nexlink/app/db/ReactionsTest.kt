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
        val e = Reactions.Entry(Reactions.ref("ok"), mapOf("123456789" to "👍"), at = 10_000_000L)
        val msgs = listOf(
            Triple(1L, 1_000L, "ok"),
            Triple(2L, 5_000_000L, "ok"),            // newest "ok" before the reaction
            Triple(3L, 9_000_000L, "something else"),
            Triple(4L, 20_000_000L, "ok"),           // sent after the reaction: not it
        )
        val out = Reactions.assign(mapOf(e.ref to e), msgs)
        assertEquals(setOf(2L), out.keys)
    }

    @Test fun labelCountsSameEmoji() {
        assertEquals("👍 2", Reactions.label(Reactions.Entry("r", mapOf(Reactions.ME to "👍", "1" to "👍"), 0)))
        assertEquals("👍 3 ❤️", Reactions.label(Reactions.Entry("r",
            mapOf(Reactions.ME to "👍", "1" to "👍", "2" to "❤️", "3" to "👍"), 0)))
        assertNull(Reactions.label(Reactions.Entry("r", emptyMap(), 0)))
    }

    // ── Plain-text reactions (normal chats) ──

    @Test fun plainTextIsReadable() {
        assertEquals("Reacted 👍 to “see you at 5”", Reactions.plainText("👍", "see you at 5"))
        assertEquals("Removed a reaction from “see you at 5”", Reactions.plainText(null, "see you at 5"))
    }

    @Test fun plainRoundTrip() {
        assertEquals(Reactions.Plain("❤️", "see you at 5"), Reactions.parsePlain(Reactions.plainText("❤️", "see you at 5")))
        assertEquals(Reactions.Plain(null, "see you at 5"), Reactions.parsePlain(Reactions.plainText(null, "see you at 5")))
    }

    @Test fun iphoneTapbacksAreUnderstood() {
        assertEquals(Reactions.Plain("👍", "on my way"), Reactions.parsePlain("Liked “on my way”"))
        assertEquals(Reactions.Plain("😂", "lol"), Reactions.parsePlain("Laughed at “lol”"))
        assertEquals(Reactions.Plain("❤️", "hi"), Reactions.parsePlain("Loved \"hi\""))
        assertEquals(Reactions.Plain(null, "hi"), Reactions.parsePlain("Removed a like from “hi”"))
        assertEquals(Reactions.Plain(null, "hi"), Reactions.parsePlain("Removed a question mark from “hi”"))
        assertEquals(Reactions.Plain("😀", "hi"), Reactions.parsePlain("Reacted 😀 to “hi”"))
    }

    @Test fun ordinarySentencesAreNotPlainReactions() {
        assertNull(Reactions.parsePlain("I liked “the movie” a lot"))
        assertNull(Reactions.parsePlain("Reacted badly to the news"))
        assertNull(Reactions.parsePlain("hello"))
    }

    @Test fun findQuotedMatchesWholeOrShortenedText() {
        val bodies = listOf("ok", "see you at the station around 5", "ok")
        assertEquals("ok", Reactions.findQuoted("ok", bodies))
        assertEquals("see you at the station around 5", Reactions.findQuoted("see you at the stat…", bodies))
        assertNull(Reactions.findQuoted("not in this chat", bodies))
        val long = "x".repeat(100)
        assertEquals(long, Reactions.findQuoted(Reactions.parsePlain(Reactions.plainText("👍", long))!!.quoted, listOf(long)))
    }

    @Test fun groupChatKeyIgnoresOrderAndFormat() {
        assertEquals(Reactions.chatKey(listOf("+61400000001", "0400000002")),
            Reactions.chatKey(listOf("+61400000002", "0400000001")))
        assertTrue(Reactions.chatKey(listOf("+61400000001", "+61400000002")).startsWith("g:"))
        assertEquals(Reactions.chatKey(listOf("+61400000001")), Reactions.chatKey(listOf("0400000001")))
    }
}
