package com.nexlink.app.db

import android.content.Context
import com.nexlink.app.crypto.Ratchet

/**
 * Encrypted group texts, built entirely from the 1:1 secure chats that already exist.
 *
 * A group message is one MMS to everyone. Its text part carries one sealed copy per member,
 * each encrypted with that member's own per-message keys:
 *
 *   🔒 Encrypted group message …\n[NXG1][NX2:…][NX2:…][NX2:…]
 *
 * Each phone opens the one copy made for it and ignores the rest (a copy for someone else
 * simply fails to open — Ratchet.decrypt works on a copy of the state and commits nothing on
 * failure). No group key, no extra messages, nothing new to set up: a group is encrypted when
 * this phone has per-message keys with every member, and is sent as normal text otherwise.
 *
 * Only the text is encrypted. Photos and other attachments in a group still travel as normal MMS.
 */
object GroupCrypto {
    const val TAG = "[NXG1]"
    private const val HUMAN = "🔒 Encrypted group message — update NexLink to read it.\n"
    private val BLOB = Regex("\\[NX2:[A-Za-z0-9+/=]+]")

    /** Members this phone can't encrypt to yet (no per-message keys with them). */
    fun missing(ctx: Context, members: List<String>): List<String> =
        members.filter { !CryptoStore.hasRatchet(ctx, it) }

    fun canEncrypt(ctx: Context, members: List<String>): Boolean =
        members.size > 1 && NotificationPrefs.isEncryptionEnabled(ctx) &&
            com.nexlink.app.vault.Vault.isActive(ctx) && missing(ctx, members).isEmpty()

    /** The sealed text for [members], or null when the group can't be encrypted right now. */
    fun seal(ctx: Context, members: List<String>, plaintext: String): String? {
        if (!canEncrypt(ctx, members)) return null
        return sealFor(ctx, members, plaintext)
    }

    /** [seal] without the settings check; tests drive it with simulated phones. */
    @androidx.annotation.VisibleForTesting
    internal fun sealFor(ctx: Context, members: List<String>, plaintext: String): String? {
        val sb = StringBuilder(HUMAN).append(TAG)
        for (m in members) {
            val wire = CryptoStore.outgoing(ctx, m, plaintext)
            if (wire == null || !Ratchet.isV2(wire)) return null
            sb.append(wire)
        }
        return sb.toString()
    }

    fun isSealed(text: String) = text.contains(TAG)

    sealed class Opened {
        data class Text(val text: String, val wasEncrypted: Boolean) : Opened()
        object Duplicate : Opened()
        object Unreadable : Opened()
    }

    /** Opens an incoming group text from [sender]. Plain text passes straight through. */
    fun open(ctx: Context, sender: String?, text: String): Opened {
        if (!isSealed(text)) return Opened.Text(text, false)
        if (sender.isNullOrBlank()) return Opened.Unreadable
        val blobs = BLOB.findAll(text.substringAfter(TAG)).map { it.value }.toList()
        for (b in blobs) {
            when (val r = CryptoStore.incoming(ctx, sender, b)) {
                is CryptoStore.Incoming.Text -> {
                    CryptoStore.markSessionReady(ctx, sender)
                    return Opened.Text(r.text, true)
                }
                CryptoStore.Incoming.Duplicate -> return Opened.Duplicate
                is CryptoStore.Incoming.Unreadable -> {}   // someone else's copy — try the next
            }
        }
        return Opened.Unreadable
    }
}
