package com.nexlink.app.db

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Four simulated phones running the real CryptoStore + GroupCrypto code. A has secure 1:1 chats
 * with B and C; D has never set one up. A sends one sealed group text to all of them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GroupCryptoTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    private inner class Phone(val name: String, val number: String) {
        val prefs: SharedPreferences = ctx.getSharedPreferences("gphone_$name", Context.MODE_PRIVATE)
        fun <T> run(block: () -> T): T {
            CryptoStore.testPrefs = prefs; CryptoStore.testVaultActive = true; CryptoStore.testEncryption = true
            return block()
        }
    }

    private val a = Phone("A", "+61400000001")
    private val b = Phone("B", "+61400000002")
    private val c = Phone("C", "+61400000003")
    private val d = Phone("D", "+61400000004")

    @Before fun setUp() {
        listOf(a, b, c, d).forEach { it.prefs.edit().clear().commit() }
        pair(a, b); pair(a, c)
    }

    @After fun tearDown() {
        CryptoStore.testPrefs = null; CryptoStore.testVaultActive = null; CryptoStore.testEncryption = null
    }

    /** The key-exchange texts two phones swap, delivered until they go quiet. */
    private fun pair(x: Phone, y: Phone) {
        val queue = ArrayDeque<Triple<Phone, Phone, String>>()
        x.run {
            CryptoStore.markKeySent(ctx, y.number); CryptoStore.markInitiatedTo(ctx, y.number)
            queue += Triple(x, y, CryptoStore.buildKeyExchange(ctx, y.number))
        }
        var n = 0
        while (queue.isNotEmpty()) {
            val (from, to, sms) = queue.removeFirst()
            to.run {
                if (CryptoStore.handleKeyExchange(ctx, from.number, sms)) {
                    val ours = CryptoStore.buildKeyExchange(ctx, from.number)
                    CryptoStore.afterReplySent(ctx, from.number)
                    queue += Triple(to, from, ours)
                }
            }
            assertTrue(++n <= 4)
        }
        // Per-message keys start once a message has gone each way.
        val w1 = x.run { CryptoStore.outgoing(ctx, y.number, "hi")!! }
        assertTrue(y.run { CryptoStore.incoming(ctx, x.number, w1) } is CryptoStore.Incoming.Text)
        val w2 = y.run { CryptoStore.outgoing(ctx, x.number, "hi back")!! }
        assertTrue(x.run { CryptoStore.incoming(ctx, y.number, w2) } is CryptoStore.Incoming.Text)
        assertTrue(x.run { CryptoStore.hasRatchet(ctx, y.number) })
    }

    private fun open(to: Phone, from: Phone, wire: String) = to.run { GroupCrypto.open(ctx, from.number, wire) }

    @Test fun everyMemberOpensTheirOwnCopy() {
        val wire = a.run { GroupCrypto.sealFor(ctx, listOf(c.number, b.number), "dinner at 6?") }
        assertNotNull(wire)
        assertTrue(GroupCrypto.isSealed(wire!!))
        assertFalse("plain text must not be on the wire", wire.contains("dinner"))
        // B's copy is second, so B first tries C's copy and must not be harmed by it.
        assertEquals(GroupCrypto.Opened.Text("dinner at 6?", true), open(b, a, wire))
        assertEquals(GroupCrypto.Opened.Text("dinner at 6?", true), open(c, a, wire))
    }

    @Test fun outsiderCannotOpen() {
        val wire = a.run { GroupCrypto.sealFor(ctx, listOf(b.number, c.number), "secret")!! }
        assertEquals(GroupCrypto.Opened.Unreadable, open(d, a, wire))
    }

    @Test fun duplicateDeliveryIsDropped() {
        val wire = a.run { GroupCrypto.sealFor(ctx, listOf(b.number, c.number), "once")!! }
        assertTrue(open(b, a, wire) is GroupCrypto.Opened.Text)
        assertEquals(GroupCrypto.Opened.Duplicate, open(b, a, wire))
    }

    @Test fun oneToOneChatStillWorksAfterGroupTraffic() {
        repeat(3) { i ->
            val wire = a.run { GroupCrypto.sealFor(ctx, listOf(c.number, b.number), "g$i")!! }
            assertTrue(open(b, a, wire) is GroupCrypto.Opened.Text)
            assertTrue(open(c, a, wire) is GroupCrypto.Opened.Text)
        }
        val back = b.run { CryptoStore.outgoing(ctx, a.number, "1:1 reply")!! }
        assertEquals(CryptoStore.Incoming.Text("1:1 reply", true), a.run { CryptoStore.incoming(ctx, b.number, back) })
        val fwd = a.run { CryptoStore.outgoing(ctx, b.number, "and again")!! }
        assertEquals(CryptoStore.Incoming.Text("and again", true), b.run { CryptoStore.incoming(ctx, a.number, fwd) })
    }

    @Test fun cannotSealWithoutKeysForEveryone() {
        assertEquals(listOf(d.number), a.run { GroupCrypto.missing(ctx, listOf(b.number, d.number)) })
        assertEquals(null, a.run { GroupCrypto.sealFor(ctx, listOf(b.number, d.number), "x") })
    }

    @Test fun plainGroupTextPassesThrough() {
        assertEquals(GroupCrypto.Opened.Text("hello all", false), open(b, a, "hello all"))
    }

    @Test fun encryptedReactionInsideGroup() {
        val wire = a.run { GroupCrypto.sealFor(ctx, listOf(b.number, c.number), Reactions.payload("👍", "dinner at 6?"))!! }
        val opened = open(b, a, wire) as GroupCrypto.Opened.Text
        val r = Reactions.parse(opened.text)!!
        assertEquals("👍", r.emoji)
        assertEquals(Reactions.ref("dinner at 6?"), r.ref)
    }
}
