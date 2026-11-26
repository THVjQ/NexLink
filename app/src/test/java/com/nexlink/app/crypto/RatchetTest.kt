package com.nexlink.app.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.KeyPair
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.KeyAgreement
import kotlin.random.Random

/**
 * Two simulated phones talking over an unreliable "SMS network": reordering, loss, duplicates,
 * tampering, simultaneous sends and key rotations. Every test checks the property that matters
 * for the user: each message that arrives intact opens, and nothing else breaks the chat.
 */
class RatchetTest {

    private lateinit var a: Ratchet.State
    private lateinit var b: Ratchet.State
    private lateinit var idA: KeyPair
    private lateinit var idB: KeyPair

    private fun sharedSecret(mine: KeyPair, theirs: KeyPair): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH"); ka.init(mine.private); ka.doPhase(theirs.public, true)
        return MessageDigest.getInstance("SHA-256").digest(ka.generateSecret())   // as CryptoStore does
    }

    @Before fun setUp() {
        idA = Ratchet.newKeyPair(); idB = Ratchet.newKeyPair()
        val salt = ByteArray(32).also { SecureRandom().nextBytes(it) }
        a = Ratchet.init(sharedSecret(idA, idB), salt, idA.private, idA.public, idB.public)
        b = Ratchet.init(sharedSecret(idB, idA), salt, idB.private, idB.public, idA.public)
    }

    private fun ok(s: Ratchet.State, wire: String): String {
        val r = Ratchet.decrypt(s, wire)
        assertTrue("expected Ok, got $r", r is Ratchet.Result.Ok)
        return (r as Ratchet.Result.Ok).text
    }

    @Test fun pointCompressionRoundTrips() {
        repeat(50) {
            val kp = Ratchet.newKeyPair()
            val back = Ratchet.decompress(Ratchet.compress(kp.public))
            assertTrue(back.encoded.contentEquals(kp.public.encoded))
        }
    }

    @Test fun conversationWithBurstsAndRotations() {
        val rnd = Random(42)
        var sent = 0
        val pubsA = mutableSetOf<String>()
        repeat(60) { round ->
            val (from, to) = if (round % 2 == 0) a to b else b to a
            repeat(1 + rnd.nextInt(8)) {
                val text = "msg ${sent++} ${"x".repeat(rnd.nextInt(40))}"
                assertEquals(text, ok(to, Ratchet.encrypt(from, text)))
            }
            pubsA += java.util.Base64.getEncoder().encodeToString(a.dhsPub)
        }
        assertFalse("A must have left its identity key", a.initial)
        assertTrue("A should have rotated more than once over ~270 messages", pubsA.size >= 3)
    }

    @Test fun firstRotationHappensOnFirstSendOfTheSideWithTheTurn() {
        val starter = if (a.turn) a else b
        val before = starter.dhsPub.copyOf()
        Ratchet.encrypt(starter, "hi")
        assertFalse(before.contentEquals(starter.dhsPub))
        assertFalse(starter.turn)   // must wait for the other side before rotating again
    }

    @Test fun bothSidesSendBeforeHearingEachOther() {
        val fromA = (1..5).map { Ratchet.encrypt(a, "a$it") }
        val fromB = (1..5).map { Ratchet.encrypt(b, "b$it") }
        fromB.forEachIndexed { i, w -> assertEquals("b${i + 1}", ok(a, w)) }
        fromA.forEachIndexed { i, w -> assertEquals("a${i + 1}", ok(b, w)) }
        // and the chat keeps working afterwards
        repeat(10) { assertEquals("x$it", ok(b, Ratchet.encrypt(a, "x$it"))); assertEquals("y$it", ok(a, Ratchet.encrypt(b, "y$it"))) }
    }

    @Test fun outOfOrderDelivery() {
        val wires = (0 until 20).map { it to Ratchet.encrypt(a, "m$it") }.shuffled(Random(7))
        for ((i, w) in wires) assertEquals("m$i", ok(b, w))
    }

    @Test fun lostMessagesDontBreakTheChat() {
        val wires = (0 until 20).map { Ratchet.encrypt(a, "m$it") }
        wires.filterIndexed { i, _ -> i % 3 != 0 }.forEach { ok(b, it) }
        assertEquals("after", ok(b, Ratchet.encrypt(a, "after")))
        assertEquals("reply", ok(a, Ratchet.encrypt(b, "reply")))
    }

    @Test fun lateMessageFromBeforeARotationStillOpens() {
        val early = Ratchet.encrypt(a, "early")                 // A's chain 1
        ok(b, Ratchet.encrypt(a, "sync"))
        repeat(3) { ok(a, Ratchet.encrypt(b, "b$it")) }         // B rotates, A sees it
        repeat(3) { ok(b, Ratchet.encrypt(a, "a$it")) }         // A rotates again
        assertEquals("early", ok(b, early))
    }

    @Test fun duplicateIsRecognised() {
        val w = Ratchet.encrypt(a, "once")
        ok(b, w)
        assertTrue(Ratchet.decrypt(b, w) is Ratchet.Result.Duplicate)
    }

    @Test fun tamperedMessageFailsAndLeavesStateUntouched() {
        val w = Ratchet.encrypt(a, "secret")
        val raw = java.util.Base64.getDecoder().decode(w.removePrefix(Ratchet.PREFIX).removeSuffix("]"))
        raw[raw.size - 3] = (raw[raw.size - 3].toInt() xor 1).toByte()
        val bad = Ratchet.PREFIX + java.util.Base64.getEncoder().encodeToString(raw) + "]"
        val before = b.toJson()
        assertTrue(Ratchet.decrypt(b, bad) is Ratchet.Result.Fail)
        assertEquals(before, b.toJson())
        assertEquals("secret", ok(b, w))       // the genuine one still opens
    }

    @Test fun garbageNeverThrows() {
        listOf("[NX2:]", "[NX2:!!!]", "[NX2:AAAA]", "[NX2:" + "A".repeat(200) + "]").forEach {
            assertTrue(Ratchet.decrypt(b, it) is Ratchet.Result.Fail)
        }
    }

    @Test fun keyIsRepeatedUntilAcknowledgedThenShortHeader() {
        val starter = if (a.turn) a else b
        val other = if (starter === a) b else a
        val first = Ratchet.encrypt(starter, "x")              // rotates → full key in header
        val second = Ratchet.encrypt(starter, "x")             // not acked yet → still full
        ok(other, first); ok(other, second)
        ok(starter, Ratchet.encrypt(other, "ack"))             // reply carries the ack id
        val third = Ratchet.encrypt(starter, "x")
        assertTrue("short header once acked: ${third.length} vs ${second.length}", third.length < second.length - 30)
        assertEquals("x", ok(other, third))
    }

    private fun warmUp() {
        // Both sides leave their identity keys (the first rotation on each side).
        repeat(3) { ok(b, Ratchet.encrypt(a, "a$it")); ok(a, Ratchet.encrypt(b, "b$it")) }
        assertFalse(a.initial); assertFalse(b.initial)
    }

    private fun b64(x: ByteArray) = java.util.Base64.getEncoder().encodeToString(x)

    @Test fun noRotationBeforeTheThreshold() {
        warmUp()
        val ka = b64(a.dhsPub); val kb = b64(b.dhsPub)
        repeat(20) { ok(b, Ratchet.encrypt(a, "a$it")); ok(a, Ratchet.encrypt(b, "b$it")) }
        assertEquals(ka, b64(a.dhsPub)); assertEquals(kb, b64(b.dhsPub))
    }

    @Test fun bothSidesRotateAfterFiftyMessages() {
        warmUp()
        val ka = b64(a.dhsPub); val kb = b64(b.dhsPub)
        repeat(3) {
            repeat(55) { i -> ok(b, Ratchet.encrypt(a, "a$i")) }
            repeat(55) { i -> ok(a, Ratchet.encrypt(b, "b$i")) }
        }
        assertNotEquals(ka, b64(a.dhsPub)); assertNotEquals(kb, b64(b.dhsPub))
    }

    @Test fun bothSidesRotateAfterSevenDays() {
        warmUp()
        val ka = b64(a.dhsPub); val kb = b64(b.dhsPub)
        a.stepAt -= 8L * 86_400_000L; b.stepAt -= 8L * 86_400_000L
        repeat(2) { ok(b, Ratchet.encrypt(a, "a$it")); ok(a, Ratchet.encrypt(b, "b$it")) }
        assertNotEquals(ka, b64(a.dhsPub)); assertNotEquals(kb, b64(b.dhsPub))
    }

    @Test fun neverRotatesTwiceWithoutHearingBack() {
        warmUp()
        a.stepAt -= 30L * 86_400_000L
        val first = b64(Ratchet.encrypt(a, "x").let { a.dhsPub })
        a.stepAt -= 30L * 86_400_000L
        repeat(80) { Ratchet.encrypt(a, "more") }              // B silent: A must keep its key
        assertEquals(first, b64(a.dhsPub))
    }

    @Test fun stateSurvivesSerialisation() {
        repeat(5) { ok(b, Ratchet.encrypt(a, "a$it")); ok(a, Ratchet.encrypt(b, "b$it")) }
        val held = Ratchet.encrypt(a, "held back")              // creates a skipped key on B later
        repeat(3) { ok(b, Ratchet.encrypt(a, "c$it")) }
        a = Ratchet.State.fromJson(a.toJson()); b = Ratchet.State.fromJson(b.toJson())
        assertEquals("held back", ok(b, held))
        assertEquals("after reload", ok(b, Ratchet.encrypt(a, "after reload")))
    }

    @Test fun differentSaltsGiveUnrelatedChats() {
        val salt2 = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val b2 = Ratchet.init(sharedSecret(idB, idA), salt2, idB.private, idB.public, idA.public)
        val w = Ratchet.encrypt(a, "only for the first session")
        assertTrue(Ratchet.decrypt(b2, w) is Ratchet.Result.Fail)
    }

    @Test fun wireOverheadIsComparableToV1() {
        ok(b, Ratchet.encrypt(a, "x")); ok(a, Ratchet.encrypt(b, "x")); ok(b, Ratchet.encrypt(a, "x"))
        ok(a, Ratchet.encrypt(b, "x"))
        val w = Ratchet.encrypt(a, "hello")
        // v1 is "[NXMSG1:" + b64(12) + ":" + b64(5+16) + "]" ≈ 47 chars for "hello"
        assertTrue("v2 acked message was ${w.length} chars", w.length <= 60)
    }
}
