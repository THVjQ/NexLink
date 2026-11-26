package com.nexlink.app.db

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Two simulated phones running the REAL CryptoStore key-exchange code against each other,
 * passing the exact SMS text each one would send. Covers what can't be tried without two
 * handsets with SIMs: first setup, the one-time move to random identity keys, both phones
 * re-keying at once, reset, duplicate key texts, and a contact still on an old version.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class HandshakeTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    private inner class Phone(val name: String, val number: String) {
        val prefs: SharedPreferences = ctx.getSharedPreferences("phone_$name", Context.MODE_PRIVATE)
        var vault = true
        fun <T> run(block: () -> T): T {
            CryptoStore.testPrefs = prefs; CryptoStore.testVaultActive = vault; CryptoStore.testEncryption = true
            return block()
        }
    }

    private lateinit var a: Phone
    private lateinit var b: Phone
    private val outbox = mutableListOf<Triple<Phone, Phone, String>>()   // (from, to, sms)

    @Before fun setUp() {
        a = Phone("A", "+61400000001"); b = Phone("B", "+61400000002")
        a.prefs.edit().clear().commit(); b.prefs.edit().clear().commit()
    }

    @After fun tearDown() {
        CryptoStore.testPrefs = null; CryptoStore.testVaultActive = null; CryptoStore.testEncryption = null
    }

    private fun peer(p: Phone) = if (p === a) b else a

    /** What the compose screen does when you switch encryption on. */
    private fun startEncryption(from: Phone) = from.run {
        val to = peer(from)
        CryptoStore.markKeySent(ctx, to.number); CryptoStore.markInitiatedTo(ctx, to.number)
        outbox += Triple(from, to, CryptoStore.buildKeyExchange(ctx, to.number))
    }

    /** What SmsReceiver does with an incoming text. Returns the opened text for normal messages. */
    private fun deliver(from: Phone, to: Phone, sms: String): CryptoStore.Incoming? = to.run {
        if (CryptoStore.isKeyExchange(sms)) {
            if (CryptoStore.handleKeyExchange(ctx, from.number, sms)) {
                val ours = CryptoStore.buildKeyExchange(ctx, from.number)
                CryptoStore.afterReplySent(ctx, from.number)
                outbox += Triple(to, from, ours)
            }
            null
        } else CryptoStore.incoming(ctx, from.number, sms)
    }

    /** Delivers everything queued. Fails if the phones keep answering each other (an SMS loop). */
    private fun flush(): Int {
        var n = 0
        while (outbox.isNotEmpty()) {
            val (f, t, s) = outbox.removeAt(0); deliver(f, t, s)
            assertTrue("key texts bouncing back and forth", ++n <= 4)
        }
        return n
    }

    private fun send(from: Phone, text: String): String =
        from.run { CryptoStore.outgoing(ctx, peer(from).number, text) ?: text }

    private fun roundTrip(from: Phone, text: String, expectV2: Boolean = true) {
        val wire = send(from, text)
        assertTrue("should be encrypted: $wire", CryptoStore.isEncrypted(wire))
        if (expectV2) assertTrue("should use per-message keys: ${wire.take(12)}", wire.startsWith("[NX2:"))
        val got = deliver(from, peer(from), wire)
        assertEquals(CryptoStore.Incoming.Text(text, true), got)
    }

    // ── Tests ────────────────────────────────────────────────────────────────

    @Test fun freshSetupGivesPerMessageKeysOnBothSides() {
        startEncryption(a); flush()
        assertTrue(a.run { CryptoStore.hasRatchet(ctx, b.number) })
        assertTrue(b.run { CryptoStore.hasRatchet(ctx, a.number) })
        repeat(30) { roundTrip(a, "a$it"); roundTrip(b, "b$it") }
    }

    @Test fun safetyCodesMatchOnBothPhones() {
        startEncryption(a); flush()
        val ca = a.run { CryptoStore.safetyCode(ctx, b.number) }
        val cb = b.run { CryptoStore.safetyCode(ctx, a.number) }
        assertNotNull(ca); assertEquals(ca, cb)
        assertEquals(12, ca!!.split(" ").size)
    }

    @Test fun oldVersionContactStaysOnV1AndStillWorks() {
        // B simulates ≤2.6: no private store → no [NXV2] tag offered.
        b.vault = false
        startEncryption(a); flush()
        assertFalse(a.run { CryptoStore.hasRatchet(ctx, b.number) })
        repeat(5) { roundTrip(a, "a$it", expectV2 = false); roundTrip(b, "b$it", expectV2 = false) }
    }

    @Test fun identityRotationRekeysAnExistingV1Chat() {
        // Chat set up before either phone had the private store (old-style v1 session).
        a.vault = false; b.vault = false
        startEncryption(a); flush()
        roundTrip(a, "before", expectV2 = false)
        // Both update; A finishes its move first and rotates its identity.
        a.vault = true; b.vault = true
        val oldCodeB = b.run { CryptoStore.safetyCode(ctx, a.number) }
        a.run { CryptoStore.rotateIdentityIfNeeded(ctx) { addr, wire -> outbox += Triple(a, b, wire); assertEquals(b.number, addr) } }
        // While the re-key is in flight, A must not fall back to plain text.
        val during = send(a, "in flight")
        assertTrue(CryptoStore.isEncrypted(during))
        flush()
        assertEquals(CryptoStore.Incoming.Text("in flight", true), deliver(a, b, during))
        assertTrue(a.run { CryptoStore.hasRatchet(ctx, b.number) })
        assertTrue(b.run { CryptoStore.hasRatchet(ctx, a.number) })
        repeat(10) { roundTrip(a, "a$it"); roundTrip(b, "b$it") }
        // B sees A's new key as a security-code change only if it had A's key stored before.
        val newCodeB = b.run { CryptoStore.safetyCode(ctx, a.number) }
        assertNotEquals(oldCodeB, newCodeB)
        assertEquals(newCodeB, a.run { CryptoStore.safetyCode(ctx, b.number) })
    }

    @Test fun inFlightV1MessageFromBeforeRekeyStillOpens() {
        a.vault = false; b.vault = false
        startEncryption(a); flush()
        val oldFromB = send(b, "sent just before the re-key")          // v1, old session
        a.vault = true; b.vault = true
        a.run { CryptoStore.rotateIdentityIfNeeded(ctx) { _, wire -> outbox += Triple(a, b, wire) } }
        flush()
        assertEquals(CryptoStore.Incoming.Text("sent just before the re-key", true), deliver(b, a, oldFromB))
    }

    @Test fun bothPhonesRotatingAtTheSameTime() {
        a.vault = false; b.vault = false
        startEncryption(a); flush()
        a.vault = true; b.vault = true
        a.run { CryptoStore.rotateIdentityIfNeeded(ctx) { _, w -> outbox += Triple(a, b, w) } }
        b.run { CryptoStore.rotateIdentityIfNeeded(ctx) { _, w -> outbox += Triple(b, a, w) } }
        flush()
        repeat(10) { roundTrip(a, "a$it"); roundTrip(b, "b$it") }
    }

    @Test fun resetConnectionRecovers() {
        startEncryption(a); flush()
        repeat(3) { roundTrip(a, "x$it"); roundTrip(b, "y$it") }
        // Break B's state (e.g. restored an old backup): its next messages won't open on A.
        b.prefs.edit().remove("ratchet_" + MmsPduBuilder.normalizeToE164(a.number)).commit()
        val wire = a.run { CryptoStore.resetConnection(ctx, b.number) }
        outbox += Triple(a, b, wire); flush()
        repeat(10) { roundTrip(a, "after$it"); roundTrip(b, "back$it") }
    }

    @Test fun duplicateKeyExchangeTextDoesNotBreakTheChat() {
        startEncryption(a)
        val keyText = outbox.first().third
        flush()
        repeat(3) { roundTrip(a, "x$it"); roundTrip(b, "y$it") }
        deliver(a, b, keyText)            // the carrier delivers A's key text a second time
        flush()
        repeat(5) { roundTrip(a, "still $it"); roundTrip(b, "fine $it") }
    }

    @Test fun reinstalledContactIsFlaggedAsKeyChange() {
        startEncryption(a); flush()
        // B reinstalls: fresh storage, new key; it starts encryption again.
        b.prefs.edit().clear().commit()
        startEncryption(b); flush()
        assertTrue(a.run { CryptoStore.keyChanged(ctx, b.number) })
        repeat(5) { roundTrip(a, "x$it"); roundTrip(b, "y$it") }
    }

    @Test fun theOneWhoStartedItReinstalls() {
        startEncryption(a); flush()
        a.prefs.edit().clear().commit()
        startEncryption(a)
        assertEquals("one key out, one answer back", 2, flush())
        repeat(5) { roundTrip(a, "x$it"); roundTrip(b, "y$it") }
    }

    @Test fun normalSetupCostsExactlyTwoTexts() {
        startEncryption(a)
        assertEquals(2, flush())
    }

    @Test fun reinstallCostsExactlyTwoTexts() {
        startEncryption(a); flush()
        b.prefs.edit().clear().commit()
        startEncryption(b)
        assertEquals(2, flush())
    }

    @Test fun verifiedStateClearsWhenKeyChanges() {
        startEncryption(a); flush()
        a.run { CryptoStore.setVerified(ctx, b.number, true) }
        assertTrue(a.run { CryptoStore.isVerified(ctx, b.number) })
        b.prefs.edit().clear().commit()
        startEncryption(b); flush()
        assertFalse(a.run { CryptoStore.isVerified(ctx, b.number) })
    }

    @Test fun messageForUnknownChatIsUnreadableNotCrash() {
        startEncryption(a); flush()
        val wire = send(a, "hello")
        val stranger = Phone("C", "+61400000003")
        stranger.prefs.edit().clear().commit()
        val r = stranger.run { CryptoStore.incoming(ctx, a.number, wire) }
        assertTrue(r is CryptoStore.Incoming.Unreadable)
    }

    @Test fun plainTextPassesThrough() {
        val r = a.run { CryptoStore.incoming(ctx, b.number, "just a normal text") }
        assertEquals(CryptoStore.Incoming.Text("just a normal text", false), r)
    }
}
