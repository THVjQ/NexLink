package com.nexlink.app.vault

import android.content.Context
import android.util.Base64
import com.nexlink.app.db.DebugLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Locked backup: the whole private store in one file, encrypted with a passphrase.
 *
 * This replaces the plain XML export. Without the passphrase the file is unreadable, so it can
 * sit in Downloads, Drive or on a PC without exposing anything. It is also the only way to carry
 * messages to a new phone or a reinstall — the store's own key never leaves this phone.
 *
 * Format: "NXBK1" ‖ salt(16) ‖ iterations(int) ‖ records…
 *   Each record is length(int) ‖ IV(12) ‖ AES-256-GCM(json). Records are encrypted one at a time
 *   so a large backup never has to fit in memory. The last record is {"end":n} so a truncated
 *   file is detected instead of silently restoring half the messages.
 * Key: PBKDF2-HMAC-SHA256(passphrase, salt, 310 000).
 */
object VaultBackup {

    private val MAGIC = "NXBK1".toByteArray()
    private const val ITERATIONS = 310_000
    private val rng = SecureRandom()

    private fun deriveKey(pass: CharArray, salt: ByteArray, iters: Int): SecretKeySpec {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val k = f.generateSecret(PBEKeySpec(pass, salt, iters, 256)).encoded
        return SecretKeySpec(k, "AES")
    }

    fun export(ctx: Context, out: OutputStream, pass: CharArray): Int {
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val key = deriveKey(pass, salt, ITERATIONS)
        val d = DataOutputStream(out)
        d.write(MAGIC); d.write(salt); d.writeInt(ITERATIONS)
        var records = 0
        fun put(o: JSONObject) {
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            c.updateAAD(byteArrayOf((records shr 24).toByte(), (records shr 16).toByte(), (records shr 8).toByte(), records.toByte()))
            val ct = c.doFinal(o.toString().toByteArray(Charsets.UTF_8))
            d.writeInt(iv.size + ct.size); d.write(iv); d.write(ct)
            records++
        }
        put(JSONObject().put("kind", "header").put("app", "NexLink").put("created", System.currentTimeMillis()))
        var messages = 0
        for (t in Vault.allThreads(ctx)) {
            put(JSONObject().put("kind", "thread").put("id", t.id).put("p", JSONArray(t.participants)).put("x", t.deletedAt))
            for (m in Vault.allMessages(ctx, t.id)) {
                val o = Vault.encodeMsg(m).put("kind", "msg").put("thread", t.id)
                // Attachments travel inside the record so the file is self-contained.
                if (m.parts.isNotEmpty()) o.put("media", JSONArray().apply {
                    m.parts.forEach { p ->
                        val bytes = runCatching { VaultMediaProvider.read(ctx, p.file) }.getOrNull()
                        put(if (bytes == null) JSONObject.NULL else Base64.encodeToString(bytes, Base64.NO_WRAP))
                    }
                })
                put(o); messages++
            }
        }
        put(JSONObject().put("kind", "end").put("records", records))
        d.flush()
        DebugLog.log(ctx, DebugLog.CAT_SYSTEM, "backup", "Locked backup written · $messages messages")
        return messages
    }

    class WrongPassphrase : Exception("Wrong passphrase, or not a NexLink locked backup")

    /**
     * Merges a locked backup into the store. Chats join existing ones with the same people;
     * messages already present (same time, direction and text) are skipped.
     */
    fun import(ctx: Context, inp: InputStream, pass: CharArray): Int {
        check(Vault.isActive(ctx)) { "private storage is not active yet" }
        val d = DataInputStream(inp)
        val magic = ByteArray(5); d.readFully(magic)
        if (!magic.contentEquals(MAGIC)) throw WrongPassphrase()
        val salt = ByteArray(16); d.readFully(salt)
        val key = deriveKey(pass, salt, d.readInt())
        var index = 0
        fun next(): JSONObject? {
            val len = try { d.readInt() } catch (_: EOFException) { return null }
            val buf = ByteArray(len); d.readFully(buf)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, buf, 0, 12))
            c.updateAAD(byteArrayOf((index shr 24).toByte(), (index shr 16).toByte(), (index shr 8).toByte(), index.toByte()))
            val plain = try { c.doFinal(buf, 12, buf.size - 12) } catch (_: Exception) {
                if (index == 0) throw WrongPassphrase() else throw IllegalStateException("backup file is damaged")
            }
            index++
            return JSONObject(String(plain, Charsets.UTF_8))
        }
        val threadMap = HashMap<Long, Long>()
        val existing = HashMap<Long, MutableSet<String>>()
        var imported = 0
        var ended = false
        while (true) {
            val o = next() ?: break
            when (o.optString("kind")) {
                "thread" -> {
                    val p = o.getJSONArray("p").let { a -> (0 until a.length()).map { a.getString(it) } }
                    val local = Vault.threadFor(ctx, p)
                    threadMap[o.getLong("id")] = local
                    existing[local] = Vault.allMessages(ctx, local).map { "${it.ts}|${it.incoming}|${it.body}" }.toMutableSet()
                }
                "msg" -> {
                    val local = threadMap[o.getLong("thread")] ?: continue
                    var m = Vault.decodeMsg(0, local, o.toString())
                    if (!existing.getOrPut(local) { mutableSetOf() }.add("${m.ts}|${m.incoming}|${m.body}")) continue
                    val media = o.optJSONArray("media")
                    if (media != null) {
                        m = m.copy(parts = m.parts.mapIndexedNotNull { i, p ->
                            if (media.isNull(i)) null
                            else p.copy(file = VaultMediaProvider.save(ctx, Base64.decode(media.getString(i), Base64.NO_WRAP)))
                        })
                    }
                    Vault.add(ctx, m); imported++
                }
                "end" -> { ended = true; break }
            }
        }
        if (!ended) throw IllegalStateException("backup file is incomplete — $imported messages were restored")
        DebugLog.log(ctx, DebugLog.CAT_SYSTEM, "backup", "Locked backup restored · $imported messages")
        return imported
    }
}
