package com.nexlink.app.db

import android.content.Context
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Emoji reactions (👍 ❤️ …), in every kind of chat.
 *
 * **Encrypted chats** (1:1 with per-message keys, or a group where every member has one): the
 * reaction is ordinary text inside the encryption, carrying a hidden reference:
 *   Reacted 👍 to “see you at 5”⁣nxr1:<ref>:<emoji or ->
 * SMS has no message ids, so <ref> is a short hash of the target's text — both phones hold the
 * same plain text for a message, so they compute the same reference.
 *
 * **Normal chats**: a plain text in the style iPhones and Google Messages already send,
 *   Reacted 👍 to “see you at 5”
 * so people on other apps read it sensibly. Incoming texts in that style (and iPhone's
 * "Liked “…”" family) become reactions when the quoted text matches a message in the chat;
 * otherwise they stay ordinary messages.
 */
object Reactions {
    private const val MARK = "⁣nxr1:"
    private const val PREFS = "nexlink_reactions"
    const val ME = "me"

    val CHOICES = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")

    fun ref(body: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(body.trim().toByteArray(Charsets.UTF_8))
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(d.copyOf(8))
    }

    /** Which chat a reaction belongs to: one person, or the exact set of group members. */
    fun chatKey(participants: List<String>): String {
        val keys = participants.map { com.nexlink.app.vault.Vault.addressKey(it) }.distinct().sorted()
        return if (keys.size == 1) keys[0] else "g:" + keys.joinToString(",")
    }

    private fun snippet(body: String, max: Int): String {
        val flat = body.trim().replace('\n', ' ')
        return if (flat.length > max) flat.take(max) + "…" else flat
    }

    /** Readable text, used on its own in normal chats. */
    fun plainText(emoji: String?, targetBody: String): String {
        val s = snippet(targetBody, 60)
        return if (emoji != null) "Reacted $emoji to “$s”" else "Removed a reaction from “$s”"
    }

    /** Text to encrypt: readable part for older NexLink versions + the exact reference. */
    fun payload(emoji: String?, targetBody: String): String {
        val s = snippet(targetBody, 24)
        val human = if (emoji != null) "Reacted $emoji to “$s”" else "Removed a reaction from “$s”"
        return human + MARK + ref(targetBody) + ":" + (emoji ?: "-")
    }

    data class Parsed(val ref: String, val emoji: String?, val human: String)

    /** An encrypted-chat reaction (has the hidden reference), or null. */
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

    /** A plain-text reaction: the emoji (null = removed) and the quoted text it points at. */
    data class Plain(val emoji: String?, val quoted: String)

    private const val Q = "[“\"]"
    private const val EQ = "[”\"]"
    private val REACTED = Regex("^Reacted (\\S{1,16}) to $Q(.+)$EQ$", RegexOption.DOT_MATCHES_ALL)
    private val TAPBACK = Regex("^(Liked|Loved|Laughed at|Emphasized|Questioned|Disliked) $Q(.+)$EQ$", RegexOption.DOT_MATCHES_ALL)
    private val REMOVED = Regex("^Removed an? (?:\\S+(?: \\S+)?) from $Q(.+)$EQ$", RegexOption.DOT_MATCHES_ALL)
    private val TAPBACK_EMOJI = mapOf("Liked" to "👍", "Loved" to "❤️", "Laughed at" to "😂",
        "Emphasized" to "‼️", "Questioned" to "❓", "Disliked" to "👎")

    fun parsePlain(text: String): Plain? {
        val t = text.trim()
        REACTED.matchEntire(t)?.let { return Plain(it.groupValues[1], it.groupValues[2]) }
        TAPBACK.matchEntire(t)?.let { return Plain(TAPBACK_EMOJI[it.groupValues[1]], it.groupValues[2]) }
        REMOVED.matchEntire(t)?.let { return Plain(null, it.groupValues[1]) }
        return null
    }

    /**
     * The message a plain reaction quotes: the newest one whose text is the quote, or starts with
     * it when the quote was shortened with "…". [bodies] is newest-last plain text.
     */
    fun findQuoted(quoted: String, bodies: List<String>): String? {
        val q = quoted.trim().replace('\n', ' ')
        val prefix = when {
            q.endsWith("…")   -> q.removeSuffix("…")
            q.endsWith("...") -> q.removeSuffix("...")
            else -> null
        }
        return bodies.asReversed().firstOrNull { b ->
            val flat = b.trim().replace('\n', ' ')
            flat.isNotEmpty() && (flat == q || (prefix != null && prefix.isNotEmpty() && flat.startsWith(prefix)))
        }
    }

    /** One message's reactions: who → emoji ([ME] for this phone). [at] = newest reaction time. */
    data class Entry(val ref: String, val by: Map<String, String>, val at: Long)

    /** [who] is [ME] or the reactor's address. A null [emoji] removes theirs. */
    fun set(ctx: Context, chatKey: String, ref: String, who: String, emoji: String?,
            at: Long = System.currentTimeMillis()) = synchronized(this) {
        val whoKey = if (who == ME) ME else com.nexlink.app.vault.Vault.addressKey(who)
        val p = com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS)
        val chat = runCatching { JSONObject(p.getString(chatKey, "{}")!!) }.getOrDefault(JSONObject())
        val o = chat.optJSONObject(ref) ?: JSONObject()
        val by = o.optJSONObject("by") ?: JSONObject()
        if (emoji != null) by.put(whoKey, emoji) else by.remove(whoKey)
        if (by.length() == 0) chat.remove(ref)
        else chat.put(ref, JSONObject().put("by", by).put("at", at))
        p.edit().putString(chatKey, chat.toString()).apply()
        // Wakes any open conversation (it already watches this for private-store changes).
        runCatching { ctx.contentResolver.notifyChange(com.nexlink.app.vault.Vault.changeUri(ctx), null) }
    }

    fun forChat(ctx: Context, chatKey: String): Map<String, Entry> {
        val raw = com.nexlink.app.vault.SecurePrefs.get(ctx, PREFS).getString(chatKey, null) ?: return emptyMap()
        val chat = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        return chat.keys().asSequence().mapNotNull { r ->
            val o = chat.optJSONObject(r) ?: return@mapNotNull null
            val by = o.optJSONObject("by") ?: return@mapNotNull null
            r to Entry(r, by.keys().asSequence().associateWith { by.optString(it) }, o.optLong("at"))
        }.toMap()
    }

    /**
     * Which message each reaction belongs to: the newest message with that text sent before the
     * reaction (plus a minute's slack for clock differences). Identical texts like "ok" would
     * otherwise all light up. [messages] is (id, timestamp, plain text).
     */
    fun assign(entries: Map<String, Entry>, messages: List<Triple<Long, Long, String>>): Map<Long, Entry> {
        if (entries.isEmpty()) return emptyMap()
        val best = mutableMapOf<String, Pair<Long, Long>>()   // ref -> (id, ts)
        for ((id, ts, body) in messages) {
            if (body.isBlank()) continue
            val r = ref(body)
            val e = entries[r] ?: continue
            if (ts > e.at + 60_000L) continue
            val cur = best[r]
            if (cur == null || ts > cur.second) best[r] = id to ts
        }
        return best.entries.associate { (r, idTs) -> idTs.first to entries.getValue(r) }
    }

    /** "👍 2 ❤️" style label for under a bubble, or null when there is nothing to show. */
    fun label(e: Entry): String? = e.by.values.filter { it.isNotBlank() }
        .groupingBy { it }.eachCount().entries
        .joinToString(" ") { (emoji, n) -> if (n > 1) "$emoji $n" else emoji }
        .ifBlank { null }

    fun mine(e: Entry?): String? = e?.by?.get(ME)
}
