package com.nexlink.app.db

import android.content.Context
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Emoji reactions (👍 ❤️ …) between two NexLink phones.
 *
 * A reaction travels as an ordinary message through [CryptoStore.outgoing], so it is encrypted
 * exactly like text — it is only ever sent in a chat whose encryption is ready, never as plain
 * SMS. SMS has no message ids, so the target is named by a short hash of its text: both phones
 * hold the same plain text for a message (sender's copy and the receiver's decrypted copy), so
 * they compute the same reference.
 *
 * Wire plain text (inside the encryption):
 *   Reacted 👍 to “see you at 5”⁣nxr1:<ref>:<emoji or ->
 * The readable part is what an older NexLink that doesn't know reactions shows instead.
 */
object Reactions {
    private const val MARK = "⁣nxr1:"
    private const val PREFS = "nexlink_reactions"

    val CHOICES = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")

    fun ref(body: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(body.trim().toByteArray(Charsets.UTF_8))
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(d.copyOf(8))
    }

    fun payload(emoji: String?, targetBody: String): String {
        val flat = targetBody.trim().replace('\n', ' ')
        val snippet = if (flat.length > 24) flat.take(24) + "…" else flat
        val human = if (emoji != null) "Reacted $emoji to “$snippet”" else "Removed a reaction from “$snippet”"
        return human + MARK + ref(targetBody) + ":" + (emoji ?: "-")
    }

    data class Parsed(val ref: String, val emoji: String?, val human: String)

    fun parse(text: String): Parsed? {
        val i = text.lastIndexOf(MARK)
        if (i < 0) return null
        val rest = text.substring(i + MARK.length)
        val c = rest.indexOf(':')
        if (c <= 0) return null
        val emoji = rest.substring(c + 1).trim().takeIf { it.isNotEmpty() && it != "-" }
        if (emoji != null && emoji.length > 16) return null
        return Parsed(rest.substring(0, c), emoji, text.substring(0, i))
    }

    /** One message's reactions. [at] is when the latest one was made — see [assign]. */
    data class Entry(val ref: String, val mine: String?, val theirs: String?, val at: Long)

    fun set(ctx: Context, address: String, ref: String, emoji: String?, fromMe: Boolean,
            at: Long = System.currentTimeMillis()) = synchronized(this) {
        val key = com.nexlink.app.vault.Vault.addressKey(address)
        val p = com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
        val chat = runCatching { JSONObject(p.getString(key, "{}")!!) }.getOrDefault(JSONObject())
        val old = chat.optJSONObject(ref) ?: JSONObject()
        old.put(if (fromMe) "m" else "t", emoji ?: JSONObject.NULL)
        old.put("at", at)
        if (old.isNull("m") && old.isNull("t")) chat.remove(ref) else chat.put(ref, old)
        p.edit().putString(key, chat.toString()).apply()
        // Wakes any open conversation (it already watches this for private-store changes).
        runCatching { ctx.contentResolver.notifyChange(com.nexlink.app.vault.Vault.changeUri(ctx), null) }
    }

    fun forChat(ctx: Context, address: String): Map<String, Entry> {
        val key = com.nexlink.app.vault.Vault.addressKey(address)
        val raw = com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS).getString(key, null) ?: return emptyMap()
        val chat = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        return chat.keys().asSequence().mapNotNull { r ->
            val o = chat.optJSONObject(r) ?: return@mapNotNull null
            fun s(k: String) = if (o.isNull(k)) null else o.optString(k).takeIf { it.isNotEmpty() }
            r to Entry(r, s("m"), s("t"), o.optLong("at"))
        }.toMap()
    }

    /**
     * Which message each reaction belongs to: the newest message with that text sent before the
     * reaction (plus a minute's slack for clock differences). Identical texts like "ok" would
     * otherwise all light up. [messages] is (id, timestamp, plain text).
     */
    fun assign(entries: Map<String, Entry>, messages: List<Triple<Long, Long, String>>): Map<Long, Entry> {
        if (entries.isEmpty()) return emptyMap()
        val out = mutableMapOf<Long, Entry>()
        val best = mutableMapOf<String, Pair<Long, Long>>()   // ref -> (id, ts)
        for ((id, ts, body) in messages) {
            if (body.isBlank()) continue
            val r = ref(body)
            val e = entries[r] ?: continue
            if (ts > e.at + 60_000L) continue
            val cur = best[r]
            if (cur == null || ts > cur.second) best[r] = id to ts
        }
        for ((r, idTs) in best) out[idTs.first] = entries.getValue(r)
        return out
    }

    /** "👍 ❤️" style label for under a bubble, or null when there is nothing to show. */
    fun label(e: Entry): String? =
        if (e.theirs != null && e.theirs == e.mine) "${e.mine} 2"
        else listOfNotNull(e.theirs, e.mine).joinToString(" ").ifBlank { null }
}
