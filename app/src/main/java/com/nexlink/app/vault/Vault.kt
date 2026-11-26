package com.nexlink.app.vault

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import com.nexlink.app.db.SmsHelper
import com.nexlink.shared.Conversation
import com.nexlink.shared.SmsMessage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/**
 * NexLink's private message store.
 *
 * Once set up, every text and MMS lives here instead of Android's shared SMS database. Each row is
 * a single sealed blob (see [VaultKey]): the phone number, the time, the text and the read state
 * are all inside it. On disk the only thing in the clear is an opaque thread number per row, so
 * the file shows *how many* messages there are and which ones belong together — never who, when
 * or what.
 *
 * Deleting moves a message or chat to the recycle bin for [BIN_DAYS] days, then it is purged —
 * including its attachment files. SQLite runs with secure_delete so purged rows are overwritten.
 */
object Vault {

    const val BIN_DAYS = 7
    private const val BIN_MS = BIN_DAYS * 86_400_000L

    // Message boxes, matching Telephony.Sms.MESSAGE_TYPE_* so status logic reads the same.
    const val BOX_INBOX  = 1
    const val BOX_SENT   = 2
    const val BOX_OUTBOX = 4
    const val BOX_FAILED = 5

    // Delivery status, matching Telephony.Sms.STATUS_*.
    const val STATUS_NONE     = -1
    const val STATUS_COMPLETE = 0
    const val STATUS_FAILED   = 64

    private const val PREFS = "nx_vault_state"
    private const val KEY_READY = "ready"

    private val rng = SecureRandom()

    // ── Model ─────────────────────────────────────────────────────────────────

    data class Part(val file: String, val mime: String, val name: String?)

    data class Msg(
        val id: Long,
        val threadId: Long,
        val address: String,          // sender (incoming) or first recipient (outgoing)
        val body: String,
        val ts: Long,
        val box: Int,
        val status: Int = STATUS_NONE,
        val read: Boolean = true,
        val isMms: Boolean = false,
        val parts: List<Part> = emptyList(),
        val encrypted: Boolean = false,   // arrived or was sent end-to-end encrypted
        val deletedAt: Long = 0L
    ) {
        val incoming get() = box == BOX_INBOX
    }

    data class Thread(
        val id: Long,
        val participants: List<String>,
        val snippet: String = "",
        val date: Long = 0L,
        val unread: Int = 0,
        val deletedAt: Long = 0L
    )

    // ── State ─────────────────────────────────────────────────────────────────

    /** True once existing messages have been moved in and new ones are written here. */
    fun isActive(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_READY, false)

    internal fun setActive(ctx: Context, on: Boolean) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_READY, on).commit()

    /** Observers register on this; every write notifies it so open screens refresh. */
    fun changeUri(ctx: Context): Uri = Uri.parse("content://${ctx.packageName}.vaultmedia/changed")

    private fun changed(ctx: Context) =
        runCatching { ctx.contentResolver.notifyChange(changeUri(ctx), null) }

    // ── Database ──────────────────────────────────────────────────────────────

    private class Db(ctx: Context) : SQLiteOpenHelper(ctx, "vault.db", null, 1) {
        override fun onConfigure(db: SQLiteDatabase) {
            // This PRAGMA returns a row, and execSQL refuses statements that return rows.
            db.rawQuery("PRAGMA secure_delete = ON", null).use { it.moveToFirst() }
        }
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE threads (id INTEGER PRIMARY KEY, blob BLOB NOT NULL)")
            // `bin` is the one flag kept outside the sealed blob: whether a row is in the recycle
            // bin. Without it, finding deleted messages means decrypting every message.
            db.execSQL("CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT, thread_id INTEGER NOT NULL, bin INTEGER NOT NULL DEFAULT 0, blob BLOB NOT NULL)")
            db.execSQL("CREATE INDEX idx_messages_thread ON messages(thread_id, bin)")
            db.execSQL("CREATE INDEX idx_messages_bin ON messages(bin)")
        }
        override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {}
    }

    @Volatile private var db: Db? = null
    private fun db(ctx: Context): SQLiteDatabase {
        db?.let { return it.writableDatabase }
        synchronized(this) {
            if (db == null) db = Db(ctx.applicationContext)
            return db!!.writableDatabase
        }
    }

    private val lock = Any()

    // Decrypted thread table, loaded once. Threads are few (hundreds) so this stays small.
    private var threads: MutableMap<Long, Thread>? = null
    private val byKey = HashMap<String, Long>()

    private fun threadsLoaded(ctx: Context): MutableMap<Long, Thread> {
        threads?.let { return it }
        val map = LinkedHashMap<Long, Thread>()
        db(ctx).rawQuery("SELECT id, blob FROM threads", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                runCatching { decodeThread(id, VaultKey.openString(ctx, c.getBlob(1), aadThread(id))) }
                    .getOrNull()?.let { map[id] = it }
            }
        }
        byKey.clear()
        map.values.forEach { byKey[participantsKey(it.participants)] = it.id }
        threads = map
        return map
    }

    private fun aadThread(id: Long) = "t:$id".toByteArray()
    private fun aadMsg(id: Long)    = "m:$id".toByteArray()

    // ── Address keys ──────────────────────────────────────────────────────────

    /** Same collapsing rule as the rest of the app: last 9 digits, or the lowercased text. */
    fun addressKey(address: String): String {
        val digits = address.replace("[^\\d]".toRegex(), "")
        return when {
            digits.length >= 9  -> digits.takeLast(9)
            digits.isNotEmpty() -> digits
            else                -> address.trim().lowercase()
        }
    }

    fun participantsKey(p: Collection<String>) =
        p.map { addressKey(it) }.filter { it.isNotBlank() }.toSortedSet().joinToString("|")

    // ── Threads ───────────────────────────────────────────────────────────────

    /**
     * The thread for this set of people, created if new. [preferredId] lets the one-time move keep
     * each existing chat's number, so pins, categories and group names keyed on it carry over.
     */
    fun threadFor(ctx: Context, participants: Collection<String>, preferredId: Long = 0L): Long = synchronized(lock) {
        val map = threadsLoaded(ctx)
        val key = participantsKey(participants)
        byKey[key]?.let { existing ->
            val t = map[existing]
            if (t != null && t.deletedAt != 0L) putThread(ctx, t.copy(deletedAt = 0L))
            return existing
        }
        var id = preferredId
        if (id <= 0L || map.containsKey(id)) {
            // New chats get a large random number: never collides with the small sequential
            // numbers Android's database used, and doesn't reveal how many chats exist.
            do { id = (rng.nextLong() and 0x3FFF_FFFF_FFFF_FFFFL) or (1L shl 40) } while (map.containsKey(id))
        }
        val clean = participants.map { it.trim() }.filter { it.isNotBlank() }.distinctBy { addressKey(it) }
        putThread(ctx, Thread(id, clean))
        id
    }

    fun thread(ctx: Context, id: Long): Thread? = synchronized(lock) { threadsLoaded(ctx)[id] }

    private fun putThread(ctx: Context, t: Thread) {
        val blob = VaultKey.sealString(ctx, encodeThread(t).toString(), aadThread(t.id))
        db(ctx).insertWithOnConflict("threads", null, ContentValues().apply {
            put("id", t.id); put("blob", blob)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        val map = threadsLoaded(ctx)
        map[t.id] = t
        byKey[participantsKey(t.participants)] = t.id
    }

    fun setParticipants(ctx: Context, threadId: Long, participants: List<String>) = synchronized(lock) {
        val t = threadsLoaded(ctx)[threadId] ?: return@synchronized
        byKey.remove(participantsKey(t.participants))
        putThread(ctx, t.copy(participants = participants))
        changed(ctx)
    }

    fun conversations(ctx: Context, limit: Int = 0): List<Conversation> {
        val list = synchronized(lock) {
            threadsLoaded(ctx).values.filter { it.deletedAt == 0L && it.date > 0L }
                .sortedByDescending { it.date }
                .let { if (limit > 0) it.take(limit) else it }
        }
        return list.map { t ->
            val primary = t.participants.firstOrNull() ?: ""
            val name = when {
                t.participants.size > 1  -> t.participants.joinToString(", ") { SmsHelper.getContactName(ctx, it) }
                t.participants.size == 1 -> SmsHelper.getContactName(ctx, primary)
                else                     -> "Unknown sender"
            }
            Conversation(
                threadId     = t.id,
                address      = primary,
                participants = t.participants,
                contactName  = name,
                lastMessage  = t.snippet,
                timestamp    = t.date,
                unreadCount  = t.unread
            )
        }
    }

    // ── Messages ──────────────────────────────────────────────────────────────

    // Decrypted rows of recently opened chats, so reopening one is instant. Small (8 chats) and
    // in memory only; every write to a chat drops its entry.
    private val cache = object : LinkedHashMap<Long, List<Msg>>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Long, List<Msg>>) = size > 8
    }

    private var cacheGen = 0L   // bumped on every invalidation; a read that raced a write isn't cached

    private fun invalidate(threadId: Long) = synchronized(cache) { cacheGen++; cache.remove(threadId) }

    private fun rows(ctx: Context, threadId: Long, bin: Boolean? = null): List<Msg> {
        val all = synchronized(cache) { cache[threadId] } ?: run {
            val gen = synchronized(cache) { cacheGen }
            val out = mutableListOf<Msg>()
            db(ctx).rawQuery("SELECT id, thread_id, blob FROM messages WHERE thread_id = ?",
                arrayOf(threadId.toString())).use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    runCatching { decodeMsg(id, c.getLong(1), VaultKey.openString(ctx, c.getBlob(2), aadMsg(id))) }
                        .getOrNull()?.let { out += it }
                }
            }
            synchronized(cache) { if (cacheGen == gen) cache[threadId] = out }
            out
        }
        return when (bin) {
            null  -> all
            true  -> all.filter { it.deletedAt != 0L }
            false -> all.filter { it.deletedAt == 0L }
        }
    }

    /** True if this chat is already decrypted in memory (opening it will be instant). */
    fun isCached(threadId: Long) = synchronized(cache) { cache.containsKey(threadId) }

    /**
     * Just the newest [limit] messages, decrypted without touching the rest — enough to paint
     * the screen while the whole chat loads. Row ids rise with arrival, so newest = highest id.
     */
    fun recentMessages(ctx: Context, threadId: Long, limit: Int): List<SmsMessage> {
        if (isCached(threadId)) return messages(ctx, threadId)
        val out = mutableListOf<Msg>()
        db(ctx).rawQuery("SELECT id, thread_id, blob FROM messages WHERE thread_id = ? AND bin = 0 ORDER BY id DESC LIMIT $limit",
            arrayOf(threadId.toString())).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                runCatching { decodeMsg(id, c.getLong(1), VaultKey.openString(ctx, c.getBlob(2), aadMsg(id))) }
                    .getOrNull()?.let { out += it }
            }
        }
        return toBubbles(ctx, threadId, out)
    }

    fun msg(ctx: Context, id: Long): Msg? {
        db(ctx).rawQuery("SELECT id, thread_id, blob FROM messages WHERE id = ?", arrayOf(id.toString())).use { c ->
            if (!c.moveToFirst()) return null
            return runCatching { decodeMsg(id, c.getLong(1), VaultKey.openString(ctx, c.getBlob(2), aadMsg(id))) }.getOrNull()
        }
    }

    private fun write(ctx: Context, m: Msg): Long {
        val d = db(ctx)
        val id = if (m.id > 0) m.id else
            d.insert("messages", null, ContentValues().apply {
                put("thread_id", m.threadId); put("blob", ByteArray(0))
            })
        invalidate(m.threadId)
        val blob = VaultKey.sealString(ctx, encodeMsg(m.copy(id = id)).toString(), aadMsg(id))
        d.update("messages", ContentValues().apply {
            put("thread_id", m.threadId); put("blob", blob); put("bin", if (m.deletedAt != 0L) 1 else 0)
        }, "id = ?", arrayOf(id.toString()))
        return id
    }

    /** Recomputes a thread's preview, date and unread count from its live messages. */
    private fun refreshThread(ctx: Context, threadId: Long) {
        val t = threadsLoaded(ctx)[threadId] ?: return
        val live = rows(ctx, threadId, bin = false)
        val last = live.maxByOrNull { it.ts }
        putThread(ctx, t.copy(
            snippet = last?.let { snippetOf(it) } ?: "",
            date    = last?.ts ?: 0L,
            unread  = live.count { it.incoming && !it.read }
        ))
    }

    private fun snippetOf(m: Msg): String {
        if (m.body == com.nexlink.app.receivers.UNREADABLE_MARKER) return "🔒 Couldn't unlock this message"
        if (m.body.isNotBlank()) return m.body
        val p = m.parts.firstOrNull() ?: return ""
        return when {
            p.mime.startsWith("image/") -> "📷 Photo"
            p.mime.startsWith("video/") -> "🎬 Video"
            p.mime.startsWith("audio/") -> "🎤 Voice message"
            else                         -> "📎 ${p.name ?: "File"}"
        }
    }

    /** Adds a message. Returns its id. */
    fun add(ctx: Context, m: Msg): Long = synchronized(lock) {
        val id = write(ctx, m.copy(id = 0L))
        val t = threadsLoaded(ctx)[m.threadId]
        if (t != null) {
            // Cheap update instead of a full re-scan: the new message is usually the newest.
            val newer = m.ts >= t.date
            putThread(ctx, t.copy(
                snippet   = if (newer) snippetOf(m) else t.snippet,
                date      = maxOf(t.date, m.ts),
                unread    = t.unread + if (m.incoming && !m.read) 1 else 0,
                deletedAt = 0L
            ))
        }
        id
    }.also { changed(ctx) }

    fun update(ctx: Context, id: Long, fn: (Msg) -> Msg) {
        synchronized(lock) {
            val m = msg(ctx, id) ?: return
            write(ctx, fn(m))
            refreshThread(ctx, m.threadId)
        }
        changed(ctx)
    }

    fun setStatus(ctx: Context, id: Long, box: Int? = null, status: Int? = null) =
        update(ctx, id) { it.copy(box = box ?: it.box, status = status ?: it.status) }

    fun markRead(ctx: Context, threadId: Long) {
        synchronized(lock) {
            val unread = rows(ctx, threadId, bin = false).filter { it.incoming && !it.read }
            if (unread.isEmpty()) return
            unread.forEach { write(ctx, it.copy(read = true)) }
            refreshThread(ctx, threadId)
        }
        changed(ctx)
    }

    /** Messages of one chat as the conversation screen shows them (one bubble per attachment). */
    fun messages(ctx: Context, threadId: Long): List<SmsMessage> =
        toBubbles(ctx, threadId, rows(ctx, threadId, bin = false))

    private fun toBubbles(ctx: Context, threadId: Long, rows: List<Msg>): List<SmsMessage> {
        val primary = thread(ctx, threadId)?.participants?.firstOrNull() ?: ""
        val group = (thread(ctx, threadId)?.participants?.size ?: 0) > 1
        val out = mutableListOf<SmsMessage>()
        for (m in rows.sortedBy { it.ts }) {
            val sender = if (m.incoming && group) SmsHelper.getContactName(ctx, m.address) else null
            val base = SmsMessage(
                id = m.id, threadId = threadId, address = if (m.incoming) m.address else primary,
                body = m.body, timestamp = m.ts, isIncoming = m.incoming, senderName = sender,
                isMms = m.isMms, deliveryStatus = m.status,
                isFailed = m.box == BOX_FAILED, isPendingSend = m.box == BOX_OUTBOX
            )
            if (m.parts.isEmpty()) { out += base; continue }
            // Same layout as Android's database gave: one bubble per attachment, caption after.
            m.parts.forEachIndexed { idx, p ->
                val voice = p.mime.startsWith("audio/")
                out += base.copy(
                    id        = if (idx == 0) m.id else -(m.id + idx * 1_000_000L),
                    body      = when {
                        voice                       -> "🎤 Voice message"
                        p.mime.startsWith("image/") -> ""
                        p.mime.startsWith("video/") -> "🎬 Video"
                        else                         -> "📎 ${p.name ?: "File"}"
                    },
                    timestamp = m.ts + idx,
                    isMms     = true,
                    isVoice   = voice,
                    mediaUri  = VaultMediaProvider.uriFor(ctx, p.file, p.mime).toString(),
                    mimeType  = p.mime
                )
            }
            if (m.body.isNotBlank()) out += base.copy(id = -m.id, timestamp = m.ts + m.parts.size, isMms = true)
        }
        return out
    }

    /** Maps a bubble id (including the synthetic per-attachment ids) back to its row. */
    fun rowIdFor(bubbleId: Long): Long = if (bubbleId > 0) bubbleId else (-bubbleId) % 1_000_000L

    fun isEncrypted(ctx: Context, bubbleId: Long) = msg(ctx, rowIdFor(bubbleId))?.encrypted == true

    fun mediaForThread(ctx: Context, threadId: Long): List<String> =
        rows(ctx, threadId, bin = false).flatMap { m ->
            m.parts.filter { it.mime.startsWith("image/") || it.mime.startsWith("video/") }
                .map { VaultMediaProvider.uriFor(ctx, it.file, it.mime).toString() }
        }

    fun filesForThread(ctx: Context, threadId: Long): List<Pair<String, String>> =
        rows(ctx, threadId, bin = false).flatMap { m ->
            m.parts.filterNot { it.mime.startsWith("image/") || it.mime.startsWith("video/") || it.mime.startsWith("text/") }
                .map { VaultMediaProvider.uriFor(ctx, it.file, it.mime).toString() to (it.name ?: "file") }
        }

    // ── Delete / recycle bin ──────────────────────────────────────────────────

    fun deleteMessage(ctx: Context, bubbleId: Long) {
        update(ctx, rowIdFor(bubbleId)) { it.copy(deletedAt = System.currentTimeMillis()) }
    }

    fun deleteThread(ctx: Context, threadId: Long) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            rows(ctx, threadId, bin = false).forEach { write(ctx, it.copy(deletedAt = now)) }
            threadsLoaded(ctx)[threadId]?.let { putThread(ctx, it.copy(deletedAt = now)) }
        }
        changed(ctx)
    }

    data class BinThread(val thread: Thread, val name: String, val messages: Int)
    data class BinMessage(val msg: Msg, val name: String)

    fun binThreads(ctx: Context): List<BinThread> {
        val ts = synchronized(lock) { threadsLoaded(ctx).values.filter { it.deletedAt != 0L } }
        return ts.sortedByDescending { it.deletedAt }.map { t ->
            BinThread(t, t.participants.joinToString(", ") { SmsHelper.getContactName(ctx, it) },
                android.database.DatabaseUtils.queryNumEntries(db(ctx), "messages", "thread_id = ? AND bin = 1",
                    arrayOf(t.id.toString())).toInt())
        }
    }

    /** Single messages deleted from chats that are themselves still live. */
    fun binMessages(ctx: Context): List<BinMessage> {
        val live = synchronized(lock) { threadsLoaded(ctx).values.filter { it.deletedAt == 0L }.toList() }
        return live.flatMap { t ->
            rows(ctx, t.id, bin = true).map {
                BinMessage(it, SmsHelper.getContactName(ctx, it.address))
            }
        }.sortedByDescending { it.msg.deletedAt }
    }

    fun restoreThread(ctx: Context, threadId: Long) {
        synchronized(lock) {
            val t = threadsLoaded(ctx)[threadId] ?: return
            val since = t.deletedAt
            // Only bring back what was deleted along with the chat, not messages binned earlier.
            rows(ctx, threadId, bin = true).filter { it.deletedAt >= since }.forEach { write(ctx, it.copy(deletedAt = 0L)) }
            putThread(ctx, t.copy(deletedAt = 0L))
            refreshThread(ctx, threadId)
        }
        changed(ctx)
    }

    fun restoreMessage(ctx: Context, id: Long) = update(ctx, id) { it.copy(deletedAt = 0L) }

    /** Permanently removes bin items older than [BIN_DAYS] days ([all] = everything in the bin). */
    fun purgeBin(ctx: Context, all: Boolean = false) {
        val cutoff = if (all) Long.MAX_VALUE else System.currentTimeMillis() - BIN_MS
        synchronized(lock) {
            val d = db(ctx)
            for (t in threadsLoaded(ctx).values.toList()) {
                for (m in rows(ctx, t.id, bin = true)) {
                    if (m.deletedAt <= cutoff) {
                        m.parts.forEach { VaultMediaProvider.deleteFile(ctx, it.file) }
                        d.delete("messages", "id = ?", arrayOf(m.id.toString())); invalidate(m.threadId)
                    }
                }
                if (t.deletedAt != 0L && t.deletedAt <= cutoff &&
                    DatabaseUtilsCompat.count(d, t.id) == 0L) {
                    d.delete("threads", "id = ?", arrayOf(t.id.toString()))
                    threadsLoaded(ctx).remove(t.id)
                    byKey.remove(participantsKey(t.participants))
                }
            }
        }
        changed(ctx)
    }

    fun purgeMessage(ctx: Context, id: Long) {
        synchronized(lock) {
            val m = msg(ctx, id) ?: return
            m.parts.forEach { VaultMediaProvider.deleteFile(ctx, it.file) }
            db(ctx).delete("messages", "id = ?", arrayOf(id.toString()))
            invalidate(m.threadId)
            refreshThread(ctx, m.threadId)
        }
        changed(ctx)
    }

    fun purgeThread(ctx: Context, threadId: Long) {
        synchronized(lock) {
            val t = threadsLoaded(ctx)[threadId] ?: return
            rows(ctx, threadId, bin = true).forEach { m ->
                m.parts.forEach { VaultMediaProvider.deleteFile(ctx, it.file) }
                db(ctx).delete("messages", "id = ?", arrayOf(m.id.toString()))
            }
            invalidate(threadId)
            if (DatabaseUtilsCompat.count(db(ctx), threadId) == 0L) {
                db(ctx).delete("threads", "id = ?", arrayOf(threadId.toString()))
                threadsLoaded(ctx).remove(threadId)
                byKey.remove(participantsKey(t.participants))
            }
        }
        changed(ctx)
    }

    private object DatabaseUtilsCompat {
        fun count(d: SQLiteDatabase, threadId: Long): Long =
            android.database.DatabaseUtils.queryNumEntries(d, "messages", "thread_id = ?", arrayOf(threadId.toString()))
    }

    // ── Counting / export ─────────────────────────────────────────────────────

    @androidx.annotation.VisibleForTesting internal fun dbPath(ctx: Context): String = db(ctx).path

    fun messageCount(ctx: Context): Long =
        android.database.DatabaseUtils.queryNumEntries(db(ctx), "messages")

    fun allThreads(ctx: Context): List<Thread> = synchronized(lock) { threadsLoaded(ctx).values.toList() }

    fun allMessages(ctx: Context, threadId: Long): List<Msg> = rows(ctx, threadId)

    /** Removes everything — used only when a failed first move has to start over. */
    internal fun wipe(ctx: Context) = synchronized(lock) {
        db(ctx).delete("messages", null, null)
        db(ctx).delete("threads", null, null)
        threads = null; byKey.clear()
        synchronized(cache) { cache.clear() }
        VaultMediaProvider.deleteAll(ctx)
    }

    /** Re-inserts a message from a locked backup, keeping its thread and state. */
    internal fun importMsg(ctx: Context, m: Msg) = synchronized(lock) {
        write(ctx, m.copy(id = 0L))
        refreshThread(ctx, m.threadId)
    }

    internal fun importThread(ctx: Context, t: Thread) = synchronized(lock) { putThread(ctx, t) }

    // ── Encoding ──────────────────────────────────────────────────────────────

    private fun encodeThread(t: Thread) = JSONObject().apply {
        put("p", JSONArray(t.participants)); put("s", t.snippet); put("d", t.date)
        put("u", t.unread); put("x", t.deletedAt)
    }

    private fun decodeThread(id: Long, s: String): Thread {
        val o = JSONObject(s)
        val p = o.getJSONArray("p")
        return Thread(id, (0 until p.length()).map { p.getString(it) }, o.optString("s"),
            o.optLong("d"), o.optInt("u"), o.optLong("x"))
    }

    fun encodeMsg(m: Msg) = JSONObject().apply {
        put("a", m.address); put("b", m.body); put("t", m.ts); put("x", m.box); put("st", m.status)
        put("r", m.read); put("mms", m.isMms); put("e", m.encrypted); put("del", m.deletedAt)
        if (m.parts.isNotEmpty()) put("p", JSONArray().apply {
            m.parts.forEach { put(JSONObject().apply { put("f", it.file); put("m", it.mime); put("n", it.name ?: JSONObject.NULL) }) }
        })
    }

    fun decodeMsg(id: Long, threadId: Long, s: String): Msg {
        val o = JSONObject(s)
        val parts = o.optJSONArray("p")?.let { a ->
            (0 until a.length()).map { i -> a.getJSONObject(i).let {
                Part(it.getString("f"), it.getString("m"), if (it.isNull("n")) null else it.optString("n"))
            } }
        } ?: emptyList()
        return Msg(id, threadId, o.optString("a"), o.optString("b"), o.optLong("t"), o.optInt("x", BOX_INBOX),
            o.optInt("st", STATUS_NONE), o.optBoolean("r", true), o.optBoolean("mms"), parts,
            o.optBoolean("e"), o.optLong("del"))
    }
}
