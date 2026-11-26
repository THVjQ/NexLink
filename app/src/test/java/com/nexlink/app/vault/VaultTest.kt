package com.nexlink.app.vault

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import javax.crypto.spec.SecretKeySpec

/**
 * The private store's own logic on a real (Robolectric) SQLite database: storing, the bubble
 * layout, unread counts, the recycle bin and its 7-day purge, the in-memory cache, and the
 * locked backup round trip — plus a check that nothing readable reaches the database file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class VaultTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val day = 86_400_000L

    @Before fun setUp() {
        VaultKey.testKey = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        Vault.wipe(ctx)
        Vault.setActive(ctx, true)
    }

    @After fun tearDown() { VaultKey.testKey = null }

    private fun msg(thread: Long, body: String, ts: Long, incoming: Boolean = true, read: Boolean = true,
                    address: String = "+61400000001", parts: List<Vault.Part> = emptyList()) =
        Vault.add(ctx, Vault.Msg(0, thread, address, body, ts,
            if (incoming) Vault.BOX_INBOX else Vault.BOX_SENT, read = read, isMms = parts.isNotEmpty(), parts = parts))

    @Test fun sameNumberInDifferentFormatsIsOneChat() {
        val t1 = Vault.threadFor(ctx, listOf("+61412345678"))
        val t2 = Vault.threadFor(ctx, listOf("0412 345 678"))
        assertEquals(t1, t2)
        val group = Vault.threadFor(ctx, listOf("+61412345678", "+61499999999"))
        assertTrue(group != t1)
    }

    @Test fun existingChatKeepsItsNumber() {
        assertEquals(1234L, Vault.threadFor(ctx, listOf("+61400000005"), preferredId = 1234L))
        // New chats get large random numbers, never colliding with Android's small ones.
        assertTrue(Vault.threadFor(ctx, listOf("+61400000006")) > (1L shl 40))
    }

    @Test fun messagesComeBackInOrderWithListPreview() {
        val t = Vault.threadFor(ctx, listOf("+61400000001"))
        msg(t, "second", 2000); msg(t, "first", 1000); msg(t, "third", 3000, incoming = false)
        assertEquals(listOf("first", "second", "third"), Vault.messages(ctx, t).map { it.body })
        val conv = Vault.conversations(ctx).single()
        assertEquals("third", conv.lastMessage); assertEquals(3000L, conv.timestamp)
    }

    @Test fun unreadCountsAndMarkRead() {
        val t = Vault.threadFor(ctx, listOf("+61400000001"))
        msg(t, "a", 1, read = false); msg(t, "b", 2, read = false); msg(t, "mine", 3, incoming = false, read = false)
        assertEquals(2, Vault.conversations(ctx).single().unreadCount)
        Vault.markRead(ctx, t)
        assertEquals(0, Vault.conversations(ctx).single().unreadCount)
    }

    @Test fun mmsWithTwoPhotosAndCaptionIsThreeBubbles() {
        val t = Vault.threadFor(ctx, listOf("+61400000001"))
        val p1 = Vault.Part(VaultMediaProvider.save(ctx, byteArrayOf(1, 2, 3)), "image/jpeg", null)
        val p2 = Vault.Part(VaultMediaProvider.save(ctx, byteArrayOf(4, 5)), "image/png", null)
        val id = msg(t, "look", 1000, parts = listOf(p1, p2))
        val bubbles = Vault.messages(ctx, t)
        assertEquals(3, bubbles.size)
        assertEquals(listOf(id, -(id + 1_000_000L), -id), bubbles.map { it.id })
        assertEquals("look", bubbles.last().body)
        // Every synthetic id maps back to the one row (so delete hits the right message).
        bubbles.forEach { assertEquals(id, Vault.rowIdFor(it.id)) }
        assertTrue(VaultMediaProvider.read(ctx, p1.file).contentEquals(byteArrayOf(1, 2, 3)))
    }

    @Test fun deleteRestoreAndBinContents() {
        val t = Vault.threadFor(ctx, listOf("+61400000001"))
        val keep = msg(t, "keep", 1); val gone = msg(t, "gone", 2)
        Vault.deleteMessage(ctx, gone)
        assertEquals(listOf("keep"), Vault.messages(ctx, t).map { it.body })
        assertEquals(listOf(gone), Vault.binMessages(ctx).map { it.msg.id })
        Vault.restoreMessage(ctx, gone)
        assertEquals(listOf("keep", "gone"), Vault.messages(ctx, t).map { it.body })
        assertTrue(Vault.binMessages(ctx).isEmpty())
        assertEquals(keep, Vault.messages(ctx, t).first().id)
    }

    @Test fun restoringAChatDoesNotBringBackMessagesBinnedEarlier() {
        val t = Vault.threadFor(ctx, listOf("+61400000001"))
        msg(t, "a", 1); val early = msg(t, "binned first", 2); msg(t, "c", 3)
        Vault.deleteMessage(ctx, early)
        Thread.sleep(5)
        Vault.deleteThread(ctx, t)
        assertTrue(Vault.conversations(ctx).isEmpty())
        assertEquals(1, Vault.binThreads(ctx).size)
        Vault.restoreThread(ctx, t)
        assertEquals(listOf("a", "c"), Vault.messages(ctx, t).map { it.body })
    }

    @Test fun binIsPurgedAfterSevenDaysWithItsAttachments() {
        val t = Vault.threadFor(ctx, listOf("+61400000001"))
        val part = Vault.Part(VaultMediaProvider.save(ctx, byteArrayOf(9)), "image/jpeg", null)
        val old = msg(t, "old", 1, parts = listOf(part)); val recent = msg(t, "recent", 2); msg(t, "live", 3)
        Vault.update(ctx, old) { it.copy(deletedAt = System.currentTimeMillis() - 8 * day) }
        Vault.update(ctx, recent) { it.copy(deletedAt = System.currentTimeMillis() - 2 * day) }
        Vault.purgeBin(ctx)
        assertEquals(listOf("recent"), Vault.binMessages(ctx).map { it.msg.body })
        assertFalse(File(File(ctx.filesDir, "vault_media"), part.file).exists())
        assertEquals(listOf("live"), Vault.messages(ctx, t).map { it.body })
    }

    @Test fun cacheSeesNewMessagesStraightAway() {
        val t = Vault.threadFor(ctx, listOf("+61400000001"))
        msg(t, "one", 1)
        assertEquals(1, Vault.messages(ctx, t).size)
        assertTrue(Vault.isCached(t))
        msg(t, "two", 2)
        assertEquals(2, Vault.messages(ctx, t).size)
        Vault.setStatus(ctx, Vault.messages(ctx, t).last().id, box = Vault.BOX_FAILED)
        assertTrue(Vault.messages(ctx, t).last().isFailed)
    }

    @Test fun recentMessagesReturnsTheNewestOnly() {
        val t = Vault.threadFor(ctx, listOf("+61400000001"))
        (1..100).forEach { msg(t, "m$it", it.toLong()) }
        val recent = Vault.recentMessages(ctx, t, 10)
        assertEquals((91..100).map { "m$it" }, recent.map { it.body })
    }

    @Test fun nothingReadableInTheDatabaseFile() {
        val t = Vault.threadFor(ctx, listOf("+61412345678"))
        msg(t, "the secret meeting is at noon", 1)
        val path = Vault.dbPath(ctx)
        val bytes = listOf("", "-wal", "-journal").map { File(path + it) }.filter { it.exists() }
            .fold(ByteArray(0)) { acc, f -> acc + f.readBytes() }
        assertTrue("database file not found at $path", bytes.isNotEmpty())
        val text = String(bytes, Charsets.ISO_8859_1)
        assertFalse("message text leaked", text.contains("secret meeting"))
        assertFalse("phone number leaked", text.contains("412345678"))
    }

    @Test fun lockedBackupRoundTripIncludingPhotos() {
        val t = Vault.threadFor(ctx, listOf("+61400000001", "+61400000002"))
        val part = Vault.Part(VaultMediaProvider.save(ctx, ByteArray(5000) { (it % 251).toByte() }), "image/jpeg", "p.jpg")
        msg(t, "hello group", 1000)
        msg(t, "", 2000, parts = listOf(part))
        msg(t, "reply", 3000, incoming = false)
        val out = ByteArrayOutputStream()
        assertEquals(3, VaultBackup.export(ctx, out, "correct horse".toCharArray()))

        Vault.wipe(ctx); Vault.setActive(ctx, true)
        assertEquals(3, VaultBackup.import(ctx, ByteArrayInputStream(out.toByteArray()), "correct horse".toCharArray()))
        val t2 = Vault.threadFor(ctx, listOf("+61400000002", "+61400000001"))
        val bubbles = Vault.messages(ctx, t2)
        assertEquals(listOf("hello group", "", "reply"), bubbles.map { it.body })
        val restored = Vault.allMessages(ctx, t2).first { it.parts.isNotEmpty() }.parts.single()
        assertTrue(VaultMediaProvider.read(ctx, restored.file).contentEquals(ByteArray(5000) { (it % 251).toByte() }))

        // Importing the same file again adds nothing.
        assertEquals(0, VaultBackup.import(ctx, ByteArrayInputStream(out.toByteArray()), "correct horse".toCharArray()))
    }

    @Test fun lockedBackupRejectsWrongPassphraseAndTruncation() {
        val t = Vault.threadFor(ctx, listOf("+61400000001"))
        (1..20).forEach { msg(t, "m$it", it.toLong()) }
        val out = ByteArrayOutputStream()
        VaultBackup.export(ctx, out, "right one".toCharArray())
        val file = out.toByteArray()
        try {
            VaultBackup.import(ctx, ByteArrayInputStream(file), "wrong one".toCharArray()); fail("accepted wrong passphrase")
        } catch (_: VaultBackup.WrongPassphrase) {}
        try {
            VaultBackup.import(ctx, ByteArrayInputStream(file.copyOf(file.size - 40)), "right one".toCharArray())
            fail("accepted a truncated file")
        } catch (e: Exception) { assertFalse(e is VaultBackup.WrongPassphrase) }
        assertFalse("plain text in backup", String(file, Charsets.ISO_8859_1).contains("m1"))
    }
}
