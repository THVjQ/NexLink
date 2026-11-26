package com.nexlink.app.vault

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.Telephony
import androidx.core.app.NotificationCompat
import com.nexlink.app.db.CryptoStore
import com.nexlink.app.db.DebugLog
import com.nexlink.app.db.MmsPduBuilder
import com.nexlink.app.db.SmsHelper
import com.nexlink.shared.SmsMessage
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Moving messages between Android's shared SMS database and the private store.
 *
 *  - [startIfNeeded]  one-time copy of every existing message into the store. Originals are left
 *                     where they are until the user presses "Remove copies" ([removeProviderCopies]).
 *  - [handBack]       "Switch to another texting app": writes the store's messages back into
 *                     Android's database first, so the next app isn't empty.
 */
object VaultMigration {

    private const val PREFS = "nx_vault_state"
    private const val KEY_MIGRATED_AT   = "migrated_at"
    private const val KEY_COPIES_GONE   = "provider_copies_removed"
    private const val KEY_PROGRESS      = "progress"
    private const val CHANNEL           = "nexlink_maintenance"
    private const val NOTIF_ID          = 0x5641554C   // "VAUL"

    private val running = AtomicBoolean(false)
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "VaultMigration").apply { isDaemon = true } }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isRunning() = running.get()
    fun progress(ctx: Context) = prefs(ctx).getInt(KEY_PROGRESS, 0)
    fun migratedAt(ctx: Context) = prefs(ctx).getLong(KEY_MIGRATED_AT, 0L)
    fun providerCopiesRemoved(ctx: Context) = prefs(ctx).getBoolean(KEY_COPIES_GONE, false)

    /** Kicks off the one-time move if it hasn't happened. Safe to call on every app start. */
    fun startIfNeeded(ctx: Context) {
        val app = ctx.applicationContext
        if (Vault.isActive(app)) {
            exec.execute { afterActive(app) }
            return
        }
        if (!SmsHelper.isDefaultSmsApp(app)) return
        if (!running.compareAndSet(false, true)) return
        exec.execute {
            try { migrate(app) }
            catch (e: Throwable) {
                DebugLog.log(app, DebugLog.CAT_ERROR, "vault", "Move into private storage failed: ${e.message}")
                android.util.Log.e("NexLink_Vault", "migration failed", e)
                // Not marked active, so the next start retries from a clean store.
            } finally {
                running.set(false)
                notifManager(app).cancel(NOTIF_ID)
            }
        }
    }

    /** Housekeeping that runs on every start once the store is active. */
    private fun afterActive(ctx: Context) {
        runCatching { Vault.purgeBin(ctx) }
        runCatching { CryptoStore.pruneLegacy(ctx) }
        rotateKeys(ctx)
    }

    private fun rotateKeys(ctx: Context) {
        CryptoStore.rotateIdentityIfNeeded(ctx) { address, wire ->
            runCatching { SmsHelper.sendSms(ctx, address, wire, -1, store = false) }
            Thread.sleep(1500)   // space the texts out; carriers throttle bursts
        }
    }

    // ── One-time move ─────────────────────────────────────────────────────────

    private data class Key(val ts: Long, val incoming: Boolean, val body: Int, val media: Boolean)

    private fun migrate(ctx: Context) {
        Vault.wipe(ctx)                 // a half-finished earlier attempt starts over cleanly
        val startedAt = System.currentTimeMillis()
        val threads = SmsHelper.providerThreads(ctx)
        val unread = SmsHelper.providerUnreadByThread(ctx)
        val seen = HashSet<Key>()
        DebugLog.log(ctx, DebugLog.CAT_SYSTEM, "vault", "Moving ${threads.size} chat(s) into private storage")

        threads.forEachIndexed { i, (tid, people) ->
            showProgress(ctx, i, threads.size)
            val participants = people.ifEmpty { listOf("thread:$tid") }
            val vtid = Vault.threadFor(ctx, participants, preferredId = tid)
            val msgs = SmsHelper.getProviderMessagesByThread(ctx, tid, people.firstOrNull() ?: "")
            val unreadIncoming = msgs.filter { it.isIncoming }.takeLast(unread[tid] ?: 0).map { it.id }.toSet()
            for (m in msgs) importOne(ctx, vtid, people, m, m.id in unreadIncoming, seen)
        }

        // From here on new messages are written to the store directly.
        Vault.setActive(ctx, true)
        prefs(ctx).edit().putLong(KEY_MIGRATED_AT, startedAt).apply()

        // Anything that arrived in Android's database while the copy was running.
        for ((tid, people) in SmsHelper.providerThreads(ctx)) {
            val late = SmsHelper.getProviderMessagesByThread(ctx, tid, people.firstOrNull() ?: "")
                .filter { it.timestamp >= startedAt }
            if (late.isEmpty()) continue
            val vtid = Vault.threadFor(ctx, people.ifEmpty { listOf("thread:$tid") }, preferredId = tid)
            for (m in late) importOne(ctx, vtid, people, m, m.isIncoming, seen)
        }

        val n = Vault.messageCount(ctx)
        DebugLog.log(ctx, DebugLog.CAT_SYSTEM, "vault", "Private storage active · $n messages")
        afterActive(ctx)
    }

    private fun importOne(ctx: Context, vtid: Long, people: List<String>, m: SmsMessage,
                          unread: Boolean, seen: MutableSet<Key>) {
        if (CryptoStore.isKeyExchange(m.body)) return
        var body = m.body
        var encrypted = false
        if (CryptoStore.isEncrypted(body)) {
            val who = if (m.isIncoming) m.address else people.firstOrNull() ?: m.address
            when (val r = CryptoStore.incoming(ctx, who, body)) {
                is CryptoStore.Incoming.Text -> { body = r.text; encrypted = true }
                else -> {}   // keep the wire text: better than losing the message
            }
        }
        var parts = emptyList<Vault.Part>()
        if (m.mediaUri != null && m.mimeType != null) {
            val bytes = runCatching {
                ctx.contentResolver.openInputStream(Uri.parse(m.mediaUri))?.use { it.readBytes() }
            }.getOrNull()
            if (bytes != null) {
                val name = if (body.startsWith("📎 ")) body.removePrefix("📎 ") else null
                parts = listOf(Vault.Part(VaultMediaProvider.save(ctx, bytes), m.mimeType!!, name))
                body = ""
            }
        }
        val key = Key(m.timestamp, m.isIncoming, body.hashCode(), parts.isNotEmpty())
        if (!seen.add(key)) return
        val box = when {
            m.isIncoming    -> Vault.BOX_INBOX
            m.isFailed      -> Vault.BOX_FAILED
            m.isPendingSend -> Vault.BOX_FAILED    // its send result can no longer reach this row
            else            -> Vault.BOX_SENT
        }
        Vault.add(ctx, Vault.Msg(0, vtid, if (m.isIncoming) m.address else people.firstOrNull() ?: m.address,
            body, m.timestamp, box, m.deliveryStatus, read = !unread, isMms = m.isMms,
            parts = parts, encrypted = encrypted))
    }

    // ── Remove the originals ──────────────────────────────────────────────────

    /**
     * Deletes every SMS and MMS from Android's shared database. Only ever called after the user
     * confirms in Settings, and only once the store is active and holds the copies.
     * Returns the number of rows removed.
     */
    fun removeProviderCopies(ctx: Context): Int {
        check(Vault.isActive(ctx)) { "private storage is not active" }
        var n = 0
        n += runCatching { ctx.contentResolver.delete(Telephony.Sms.CONTENT_URI, null, null) }.getOrDefault(0)
        n += runCatching { ctx.contentResolver.delete(Telephony.Mms.CONTENT_URI, null, null) }.getOrDefault(0)
        runCatching { ctx.contentResolver.delete(Uri.parse("content://mms-sms/conversations"), null, null) }
        prefs(ctx).edit().putBoolean(KEY_COPIES_GONE, true).apply()
        DebugLog.log(ctx, DebugLog.CAT_SYSTEM, "vault", "Removed $n message(s) from Android's database")
        return n
    }

    /** Messages still sitting in Android's database (for the Settings row). */
    fun providerCount(ctx: Context): Int {
        fun count(u: Uri) = runCatching {
            ctx.contentResolver.query(u, arrayOf("_id"), null, null, null)?.use { it.count } ?: 0
        }.getOrDefault(0)
        return count(Telephony.Sms.CONTENT_URI) + count(Telephony.Mms.CONTENT_URI)
    }

    // ── Hand back to Android ──────────────────────────────────────────────────

    /**
     * Writes the store's messages into Android's database so another texting app can show them.
     * If the original copies were never removed, only messages newer than the move are written,
     * so nothing is doubled. Must run while NexLink is still the default texting app.
     */
    fun handBack(ctx: Context, onProgress: (Int, Int) -> Unit = { _, _ -> }): Int {
        check(SmsHelper.isDefaultSmsApp(ctx)) { "NexLink must still be the default texting app" }
        val since = if (providerCopiesRemoved(ctx)) 0L else migratedAt(ctx)
        val threads = Vault.allThreads(ctx).filter { it.deletedAt == 0L }
        var written = 0
        threads.forEachIndexed { i, t ->
            onProgress(i, threads.size)
            val people = t.participants.filterNot { it.startsWith("thread:") }
            if (people.isEmpty()) return@forEachIndexed
            for (m in Vault.allMessages(ctx, t.id).filter { it.deletedAt == 0L && it.ts > since }.sortedBy { it.ts }) {
                if (runCatching { writeBack(ctx, people, m) }.isSuccess) written++
            }
        }
        DebugLog.log(ctx, DebugLog.CAT_SYSTEM, "vault", "Handed $written message(s) back to Android's database")
        return written
    }

    private fun writeBack(ctx: Context, people: List<String>, raw: Vault.Msg) {
        val cr = ctx.contentResolver
        val m = if (raw.body == com.nexlink.app.receivers.UNREADABLE_MARKER)
            raw.copy(body = "[NexLink: an encrypted message that couldn't be unlocked]") else raw
        if (!m.isMms && m.parts.isEmpty() && people.size == 1) {
            cr.insert(Telephony.Sms.CONTENT_URI, ContentValues().apply {
                put(Telephony.Sms.ADDRESS, if (m.incoming) m.address else people.first())
                put(Telephony.Sms.BODY, m.body)
                put(Telephony.Sms.DATE, m.ts)
                put(Telephony.Sms.TYPE, m.box)
                put(Telephony.Sms.READ, if (m.read) 1 else 0)
                put(Telephony.Sms.SEEN, 1)
                put(Telephony.Sms.STATUS, m.status)
            })
            return
        }
        val box = when (m.box) {
            Vault.BOX_INBOX  -> Telephony.Mms.MESSAGE_BOX_INBOX
            Vault.BOX_FAILED -> Telephony.Mms.MESSAGE_BOX_FAILED
            Vault.BOX_OUTBOX -> Telephony.Mms.MESSAGE_BOX_FAILED
            else             -> Telephony.Mms.MESSAGE_BOX_SENT
        }
        val uri = cr.insert(Telephony.Mms.CONTENT_URI, ContentValues().apply {
            put(Telephony.Mms.MESSAGE_TYPE, if (m.incoming) 132 else 128)
            put(Telephony.Mms.MESSAGE_BOX, box)
            put(Telephony.Mms.CONTENT_TYPE, "application/vnd.wap.multipart.related")
            put(Telephony.Mms.DATE, m.ts / 1000L)
            put(Telephony.Mms.READ, if (m.read) 1 else 0)
            put(Telephony.Mms.SEEN, 1)
            put(Telephony.Mms.THREAD_ID, Telephony.Threads.getOrCreateThreadId(ctx, people.toSet()))
        }) ?: return
        val id = android.content.ContentUris.parseId(uri)
        val addr = Uri.parse("content://mms/$id/addr")
        if (m.incoming) {
            cr.insert(addr, ContentValues().apply { put("address", m.address); put("type", 137); put("charset", 106) })
            people.filterNot { Vault.addressKey(it) == Vault.addressKey(m.address) }.forEach { p ->
                cr.insert(addr, ContentValues().apply { put("address", p); put("type", 151); put("charset", 106) })
            }
        } else {
            cr.insert(addr, ContentValues().apply { put("address", "insert-address-token"); put("type", 137); put("charset", 106) })
            people.forEach { p ->
                cr.insert(addr, ContentValues().apply {
                    put("address", MmsPduBuilder.normalizeToE164(p)); put("type", 151); put("charset", 106)
                })
            }
        }
        val partUri = Uri.parse("content://mms/$id/part")
        if (m.body.isNotBlank()) cr.insert(partUri, ContentValues().apply {
            put(Telephony.Mms.Part.CONTENT_TYPE, "text/plain"); put(Telephony.Mms.Part.CHARSET, 106)
            put(Telephony.Mms.Part.TEXT, m.body)
        })
        for (p in m.parts) {
            val bytes = runCatching { VaultMediaProvider.read(ctx, p.file) }.getOrNull() ?: continue
            val pu = cr.insert(partUri, ContentValues().apply {
                put(Telephony.Mms.Part.CONTENT_TYPE, p.mime); put(Telephony.Mms.Part.NAME, p.name ?: "attachment")
            }) ?: continue
            runCatching { cr.openOutputStream(pu)?.use { it.write(bytes) } }
        }
    }

    // ── Progress ──────────────────────────────────────────────────────────────

    private fun notifManager(ctx: Context) = ctx.getSystemService(NotificationManager::class.java)

    private fun showProgress(ctx: Context, done: Int, total: Int) {
        val pct = if (total == 0) 100 else done * 100 / total
        prefs(ctx).edit().putInt(KEY_PROGRESS, pct).apply()
        val nm = notifManager(ctx)
        if (nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Maintenance",
                NotificationManager.IMPORTANCE_LOW).apply { description = "Progress of one-off jobs such as moving messages" })
        nm.notify(NOTIF_ID, NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(com.nexlink.app.receivers.SmsNotifier.notifIconRes(ctx))
            .setContentTitle("Moving messages into private storage")
            .setContentText("$done of $total chats")
            .setProgress(total, done, false)
            .setOngoing(true).setSilent(true)
            .build())
    }
}
